package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.SessionAgent;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.convention.TestBean;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Remise des runs {@code AGENT} (spec §5.1, §7.1, §7.2) : CAS {@code PENDING → RUNNING} seul passage avant le
 * {@code LANCER}, limite {@code runs_max}, suspension, renvoi du même {@code lancementId} sans {@code RECU}, attente
 * indéfinie d'un agent hors ligne, agent figé sur le run à la remise.
 *
 * <p>Vrai serveur, vrais clients ({@link FauxAgent}), horloge réglable. La relecture périodique (filet de 5 s) est
 * repoussée à une heure dans ce contexte : chaque test déclenche la remise lui-même (appel direct, avancement du moteur
 * ou {@link RemiseDesRuns#relire()}), ce qui rend les comptes de {@code LANCER} déterministes. Aucune attente fixe :
 * chaque attente est un sondage borné.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "scheduler.agents.relecture-ms=3600000")
class AgentRemiseTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String PAYLOAD = "{\"script\": \"/opt/scripts/sauvegarde.sh\", \"args\": [\"--complet\", \"un deux\"]}";

    /** Horloge du moteur, décalable par les tests (remise à zéro après chaque test). */
    static final HorlogeReglable HORLOGE = new HorlogeReglable();

    @TestBean
    Clock clock;

    static Clock clock() {
        return HORLOGE;
    }

    @LocalServerPort int port;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired RemiseDesRuns remise;
    @Autowired RunStateService runState;
    @Autowired RunScheduler runScheduler;
    @Autowired Engine engine;
    @Autowired LeaseService lease;
    @Autowired ClockService horloge;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.homelab.app.scheduler.VariableService variablesService;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
        HORLOGE.decalage = Duration.ZERO;
        // un tick avec l'horloge avancée prend le lease jusqu'à « + 10 h » : les autres contextes de test (horloge
        // réelle, même base H2) ne pourraient plus ticker
        jdbc.update("update scheduler_lease set expires_at = ? where holder = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), lease.instanceId());
    }

    // ------------------------------------------------------------------ remise

    @Test
    void unRunAgentPretEstRemisEtPasseRunning() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), PAYLOAD, 120);
        Run run = runPending(job);

        // chemin complet : l'avancement du moteur réveille la remise (AgentExecutor.dispatch -> signaler)
        runScheduler.advanceEnChaine();

        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());
        assertThat(lancer.script()).isEqualTo("/opt/scripts/sauvegarde.sh");
        assertThat(lancer.args()).containsExactly("--complet", "un deux");
        assertThat(lancer.timeoutSeconds()).isEqualTo(120);
        assertThat(lancer.variables()).containsEntry("APP0000_RUN_ID", String.valueOf(run.getId()))
                .containsEntry("APP0000_JOB", job.getName())
                .containsEntry("APP0000_CHAINE", run.getProduction().getChain().getName())
                .containsEntry("APP0000_DATE_PRODUCTION", run.getProduction().getDateProduction().toString())
                .containsEntry("RUN_ID", String.valueOf(run.getId()));
        assertThat(UUID.fromString(lancer.lancementId())).isNotNull();

        assertThat(statut(run)).isEqualTo(RunStatus.RUNNING);
        assertThat(agentDuRun(run)).isEqualTo(a.id());
        assertThat(lancementDuRun(run)).isEqualTo(lancer.lancementId());
        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getRemisLe()).isNotNull();
        assertThat(lu.getRecuLe()).isNull();
        assertThat(lu.getStartedAt()).isNotNull();
        assertThat(lu.getAttempt()).isEqualTo(1);

        // RECU : accusé enregistré (UPDATE ciblé sur le lancementId)
        fa.envoyer(new MessageAgent.Recu(lancer.lancementId()));
        sonder("recu_le posé", () -> runs.findById(run.getId()).orElseThrow().getRecuLe() != null);
    }

    @Test
    void unDelaiNonRenseigneVaut3600EtSansArgs() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), "{\"script\": \"/opt/x.sh\"}", null); // délai non renseigné : valeur par défaut
        Run run = runPending(job);

        assertThat(remise.remettre(a.id())).isEqualTo(1);

        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());
        assertThat(lancer.args()).isEmpty();
        assertThat(lancer.timeoutSeconds()).isEqualTo(3600);
    }

    @Test
    void deuxRemisesConcurrentesUnSeulLancer() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));

        List<Integer> envoyes = enParallele(2, () -> remise.remettre(a.id()));

        assertThat(envoyes.stream().mapToInt(Integer::intValue).sum()).isEqualTo(1);
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());
        assertThat(lancementDuRun(run)).isEqualTo(lancer.lancementId());
        // la remise suivante n'envoie rien (le run est RUNNING) ; aucun second LANCER n'est arrivé entre-temps
        assertThat(remise.remettre(a.id())).isZero();
        assertThat(lancersEnAttente(a, fa)).isEmpty();
    }

    @Test
    void leCasEstLeSeulPassage() throws Exception {
        Declare a = declarer(null);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));

        // deux remises concurrentes du même run (deux répliques) : une seule l'emporte, avec SON lancementId
        String l1 = UUID.randomUUID().toString();
        String l2 = UUID.randomUUID().toString();
        CyclicBarrier depart = new CyclicBarrier(2);
        ExecutorService fils = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> f1 = fils.submit(() -> { depart.await(); return runState.remettreAgent(run.getId(), a.id(), l1); });
            Future<Boolean> f2 = fils.submit(() -> { depart.await(); return runState.remettreAgent(run.getId(), a.id(), l2); });
            boolean r1 = f1.get(10, TimeUnit.SECONDS);
            boolean r2 = f2.get(10, TimeUnit.SECONDS);
            assertThat(r1 ^ r2).as("exactement un CAS gagnant").isTrue();
            assertThat(lancementDuRun(run)).isEqualTo(r1 ? l1 : l2);
        } finally {
            fils.shutdownNow();
        }
        assertThat(runs.findById(run.getId()).orElseThrow().getAttempt()).isEqualTo(1);
        // un run déjà RUNNING ne reçoit jamais de nouveau lancementId
        assertThat(runState.remettreAgent(run.getId(), a.id(), UUID.randomUUID().toString())).isFalse();
    }

    @Test
    void leCasRefuseUnAgentSuspenduPleinOuQuiNEstPlusCeluiDuJob() {
        Declare a = declarer(1);
        Declare autre = declarer(null);
        Job job = jobAgent(a.id(), PAYLOAD, 60);
        Run r1 = runPending(job);
        Run r2 = runPending(job);

        assertThat(runState.remettreAgent(r1.getId(), autre.id(), UUID.randomUUID().toString()))
                .as("le job vise un autre agent").isFalse();
        agentService.suspendre(a.id(), "test");
        assertThat(runState.remettreAgent(r1.getId(), a.id(), UUID.randomUUID().toString()))
                .as("agent suspendu (relu en base sous verrou)").isFalse();
        agentService.reprendre(a.id(), "test");
        assertThat(runState.remettreAgent(r1.getId(), a.id(), UUID.randomUUID().toString())).isTrue();
        assertThat(runState.remettreAgent(r2.getId(), a.id(), UUID.randomUUID().toString()))
                .as("runs_max = 1 déjà atteint").isFalse();
        assertThat(statut(r2)).isEqualTo(RunStatus.PENDING);
    }

    /**
     * 100 runs d'un coup : contenu des LANCER identique à la résolution unitaire des variables, et coût de préparation
     * affiché (résolution run par run, comme avant, contre résolution en lot) ; aucune assertion de durée.
     */
    @Test
    void centRunsRemisAvecDesLancerIdentiquesEtUnePreparationMesuree() throws Exception {
        Declare a = declarer(200);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), PAYLOAD, 90);
        List<Run> prets = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            prets.add(runPending(job));
        }
        List<Run> charges = runs.pendingsPourAgent(a.id(), horloge.now());
        long t0 = System.nanoTime();
        java.util.Map<Long, java.util.Map<String, String>> unitaire = new java.util.HashMap<>();
        for (Run r : charges) {
            unitaire.put(r.getId(), variablesService.resolve(r));
        }
        long t1 = System.nanoTime();
        java.util.Map<Long, java.util.Map<String, String>> enLot = variablesService.resolveLot(charges);
        long t2 = System.nanoTime();
        System.out.println("MESURE variables 100 runs : run par run " + (t1 - t0) / 1_000_000 + " ms, en lot "
                + (t2 - t1) / 1_000_000 + " ms");
        assertThat(enLot).isEqualTo(unitaire);

        assertThat(remise.remettre(a.id())).isEqualTo(100);
        for (int i = 0; i < 100; i++) {
            MessageAgent.Lancer l = fa.attendre(MessageAgent.Lancer.class, DELAI);
            assertThat(l.script()).isEqualTo("/opt/scripts/sauvegarde.sh");
            assertThat(l.args()).containsExactly("--complet", "un deux");
            assertThat(l.timeoutSeconds()).isEqualTo(90);
            assertThat(l.variables()).containsAllEntriesOf(unitaire.get(l.runId()))
                    .containsEntry("APP0000_RUN_ID", String.valueOf(l.runId()));
        }
        assertThat(runs.compterRunningDeLAgent(a.id())).isEqualTo(100);
    }

    @Test
    void runsMaxRespecte() throws Exception {
        Declare a = declarer(2);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), PAYLOAD, 60);
        List<Run> prets = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            prets.add(runPending(job));
        }

        assertThat(remise.remettre(a.id())).isEqualTo(2);
        MessageAgent.Lancer premier = fa.attendre(MessageAgent.Lancer.class, DELAI);
        MessageAgent.Lancer second = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(List.of(premier.runId(), second.runId())).containsExactly(prets.get(0).getId(), prets.get(1).getId());
        assertThat(prets.subList(2, 5)).allSatisfy(r -> assertThat(statut(r)).isEqualTo(RunStatus.PENDING));
        assertThat(remise.remettre(a.id())).as("plus de place").isZero();

        // fin d'un run (ce que fera le FINI de l'agent, Task 7) : une place se libère, un nouveau LANCER part
        runState.markTerminal(runs.findById(prets.get(0).getId()).orElseThrow(), RunStatus.DONE_OK, 0, null, "ok");
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        assertThat(fa.attendre(MessageAgent.Lancer.class, DELAI).runId()).isEqualTo(prets.get(2).getId());
        assertThat(runs.compterRunningDeLAgent(a.id())).isEqualTo(2);
        assertThat(prets.subList(3, 5)).allSatisfy(r -> assertThat(statut(r)).isEqualTo(RunStatus.PENDING));
    }

    @Test
    void remiseParLotPrendTousLesRunsSaufLAnnuleEtRespecteRunsMax() throws Exception {
        Declare a = declarer(8);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), PAYLOAD, 60);
        List<Run> prets = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            prets.add(runPending(job));
        }
        // un run annulé entre-temps : jamais pris, jamais envoyé
        jdbc.update("update run set status = 'ABORTED' where id = ?", prets.get(1).getId());

        int envoyes = remise.remettre(a.id());

        assertThat(envoyes).as("8 places, 9 runs PENDING").isEqualTo(8);
        List<MessageAgent.Lancer> recus = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            recus.add(fa.attendre(MessageAgent.Lancer.class, DELAI));
        }
        assertThat(recus.stream().map(MessageAgent.Lancer::lancementId).distinct()).hasSize(8);
        assertThat(recus.stream().map(MessageAgent.Lancer::runId))
                .doesNotContain(prets.get(1).getId())
                .containsExactlyInAnyOrderElementsOf(
                        prets.stream().filter(r -> !r.getId().equals(prets.get(1).getId())).limit(8)
                                .map(Run::getId).toList());
        assertThat(statut(prets.get(1))).isEqualTo(RunStatus.ABORTED);
        assertThat(runs.compterRunningDeLAgent(a.id())).isEqualTo(8);
        for (MessageAgent.Lancer l : recus) {
            Run lu = runs.findById(l.runId()).orElseThrow();
            assertThat(lu.getStatus()).isEqualTo(RunStatus.RUNNING);
            assertThat(lu.getLancementId()).isEqualTo(l.lancementId());
            assertThat(lu.getAttempt()).isEqualTo(1);
            assertThat(lu.getStartedAt()).isNotNull();
            assertThat(lu.getRemisLe()).isNotNull();
        }
        assertThat(statut(prets.get(9))).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void remettreAgentLotNeRetientQueLesRunsEncorePending() {
        Declare a = declarer(null);
        Job job = jobAgent(a.id(), PAYLOAD, 60);
        Run r1 = runPending(job);
        Run r2 = runPending(job);
        Run r3 = runPending(job);
        jdbc.update("update run set status = 'ABORTED' where id = ?", r2.getId());
        java.util.Map<Long, String> lot = new java.util.LinkedHashMap<>();
        for (Run r : List.of(r1, r2, r3)) {
            lot.put(r.getId(), UUID.randomUUID().toString());
        }

        Set<Long> pris = runState.remettreAgentLot(a.id(), lot);

        assertThat(pris).containsExactly(r1.getId(), r3.getId());
        assertThat(lancementDuRun(r1)).isEqualTo(lot.get(r1.getId()));
        assertThat(lancementDuRun(r3)).isEqualTo(lot.get(r3.getId()));
        assertThat(statut(r2)).isEqualTo(RunStatus.ABORTED);
        assertThat(runState.remettreAgentLot(a.id(), lot)).as("déjà pris : rien").isEmpty();
    }

    @Test
    void agentSuspenduNeRecoitRienPuisRecoitALaReprise() throws Exception {
        Declare a = declarer(null);
        agentService.suspendre(a.id(), "test");
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));

        assertThat(remise.remettre(a.id())).isZero();
        assertThat(remise.relire()).isZero();
        assertThat(statut(run)).isEqualTo(RunStatus.PENDING);
        assertThat(lancersEnAttente(a, fa)).isEmpty();

        // la reprise (événement après commit) réveille la remise
        agentService.reprendre(a.id(), "test");
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());
        assertThat(statut(run)).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void unAgentNonConnecteIciNeRecoitRien() {
        Declare a = declarer(null);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));

        assertThat(remise.remettre(a.id())).isZero();
        assertThat(statut(run)).as("le run attend son agent, sans limite").isEqualTo(RunStatus.PENDING);
    }

    @Test
    void laRelecturePeriodiqueRemetEtRenvoie() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));

        assertThat(remise.relire()).isEqualTo(1);
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());

        // sans RECU : rien avant 60 s, puis le même LANCER sur la connexion vivante
        HORLOGE.decalage = Duration.ofSeconds(59);
        assertThat(remise.relire()).isZero();
        HORLOGE.decalage = Duration.ofSeconds(61);
        assertThat(remise.relire()).isEqualTo(1);
        MessageAgent.Lancer renvoi = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(renvoi.lancementId()).isEqualTo(lancer.lancementId());
        assertThat(renvoi.runId()).isEqualTo(run.getId());
        assertThat(renvoi.script()).isEqualTo(lancer.script());
        assertThat(renvoi.args()).isEqualTo(lancer.args());
        assertThat(renvoi.variables()).isEqualTo(lancer.variables());
        // remis_le avancé : pas de nouveau renvoi avant 60 s de plus
        assertThat(remise.relire()).isZero();

        // RECU : plus jamais de renvoi
        fa.envoyer(new MessageAgent.Recu(lancer.lancementId()));
        sonder("recu_le posé", () -> runs.findById(run.getId()).orElseThrow().getRecuLe() != null);
        HORLOGE.decalage = Duration.ofSeconds(200);
        assertThat(remise.relire()).isZero();
        assertThat(lancementDuRun(run)).isEqualTo(lancer.lancementId());
    }

    @Test
    void unRecuDUnAutreAgentEstIgnore() throws Exception {
        Declare a = declarer(null);
        Declare b = declarer(null);
        FauxAgent fa = connecter(a);
        FauxAgent fb = connecter(b);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        String lancementId = fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId();

        Instant contactA = agents.findById(a.id()).orElseThrow().getDernierContact();
        Instant contactB = agents.findById(b.id()).orElseThrow().getDernierContact();
        HORLOGE.decalage = Duration.ofSeconds(1); // le battement suivant écrit un dernier contact distinct

        fb.envoyer(new MessageAgent.Recu(lancementId)); // pas son lancement : ignoré
        fb.battre(0);
        fa.envoyer(new MessageAgent.Recu(UUID.randomUUID().toString())); // inconnu : ignoré
        fa.battre(0);
        // les messages d'une session sont traités dans l'ordre : battement traité => RECU traité avant lui
        sonder("battements traités", () -> agents.findById(a.id()).orElseThrow().getDernierContact().isAfter(contactA)
                && agents.findById(b.id()).orElseThrow().getDernierContact().isAfter(contactB));
        assertThat(runs.findById(run.getId()).orElseThrow().getRecuLe()).isNull();
    }

    // ------------------------------------------------------------------ coupure, reconnexion

    @Test
    void agentHorsLigneLeRunResteRunningIndefiniment() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        String lancementId = fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId();
        fa.envoyer(new MessageAgent.Recu(lancementId));
        sonder("recu_le posé", () -> runs.findById(run.getId()).orElseThrow().getRecuLe() != null);
        deconnecter(a, fa);

        HORLOGE.decalage = Duration.ofHours(10);
        engine.tick();
        assertThat(jdbc.queryForObject("select holder from scheduler_lease where lease_name = ?", String.class,
                LeaseService.ENGINE_TICK)).as("le tick a bien eu lieu sur ce contexte").isEqualTo(lease.instanceId());
        runScheduler.reconcileOrphans();

        Run apres = runs.findById(run.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(apres.getEndedAt()).isNull();
        assertThat(apres.getLancementId()).isEqualTo(lancementId);
        assertThat(agentDuRun(run)).isEqualTo(a.id());
    }

    @Test
    void reconnexionRenvoieLeMemeLancementIdNonRecu() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI); // pas de RECU (envoi perdu)
        Instant remisAvant = runs.findById(run.getId()).orElseThrow().getRemisLe();
        deconnecter(a, fa);

        HORLOGE.decalage = Duration.ofSeconds(61);
        FauxAgent retour = FauxAgent.connecter(port, a.jeton());
        ouverts.add(retour);
        retour.envoyer(bonjour(a.nom(), List.of()));
        retour.attendre(MessageAgent.Bienvenue.class, DELAI);

        MessageAgent.Lancer renvoi = retour.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(renvoi.lancementId()).isEqualTo(lancer.lancementId());
        assertThat(renvoi.runId()).isEqualTo(run.getId());
        Run apres = runs.findById(run.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(apres.getLancementId()).isEqualTo(lancer.lancementId());
        assertThat(apres.getAttempt()).isEqualTo(1);
        assertThat(apres.getRemisLe()).isAfter(remisAvant);
    }

    @Test
    void pasDeRenvoiAvant60Secondes() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        fa.attendre(MessageAgent.Lancer.class, DELAI);
        deconnecter(a, fa);

        HORLOGE.decalage = Duration.ofSeconds(30);
        FauxAgent retour = FauxAgent.connecter(port, a.jeton());
        ouverts.add(retour);
        retour.envoyer(bonjour(a.nom(), List.of()));
        retour.attendre(MessageAgent.Bienvenue.class, DELAI);
        finDuBonjour(a, retour);
        assertThat(remise.renvoyerNonRecus(a.id(), Set.of())).isZero();
        assertThat(lancersEnAttente(a, retour)).isEmpty();
        assertThat(statut(run)).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void pasDeRenvoiSiLAgentLeConnait() throws Exception {
        Declare a = declarer(null);
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), PAYLOAD, 60));
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI); // RECU perdu
        Instant remisAvant = runs.findById(run.getId()).orElseThrow().getRemisLe();
        deconnecter(a, fa);

        HORLOGE.decalage = Duration.ofSeconds(61);
        FauxAgent retour = FauxAgent.connecter(port, a.jeton());
        ouverts.add(retour);
        retour.envoyer(bonjour(a.nom(), List.of(lancer.lancementId())));
        retour.attendre(MessageAgent.Bienvenue.class, DELAI);
        finDuBonjour(a, retour);

        // l'agent le connaît : il l'a donc reçu (recu_le posé), et rien n'est renvoyé, ni maintenant ni plus tard
        sonder("recu_le posé par le BONJOUR", () -> runs.findById(run.getId()).orElseThrow().getRecuLe() != null);
        HORLOGE.decalage = Duration.ofSeconds(300);
        assertThat(remise.relire()).isZero();
        assertThat(lancersEnAttente(a, retour)).isEmpty();
        assertThat(runs.findById(run.getId()).orElseThrow().getRemisLe()).isEqualTo(remisAvant);
    }

    @Test
    void changerLAgentDuJobNeDeplacePasUnRunRunning() throws Exception {
        Declare a = declarer(null);
        Declare b = declarer(null);
        FauxAgent fa = connecter(a);
        FauxAgent fb = connecter(b);
        Job job = jobAgent(a.id(), PAYLOAD, 60);
        Run enCours = runPending(job);
        assertThat(remise.remettre(a.id())).isEqualTo(1);
        String lancementId = fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId();

        // le job passe à l'agent B
        Job relu = jobs.findById(job.getId()).orElseThrow();
        relu.setAgent(agents.findById(b.id()).orElseThrow());
        jobs.save(relu);
        Run nouveau = runPending(relu);

        assertThat(remise.remettre(b.id())).isEqualTo(1);
        assertThat(fb.attendre(MessageAgent.Lancer.class, DELAI).runId()).as("seul le run PENDING suit le job")
                .isEqualTo(nouveau.getId());
        assertThat(agentDuRun(enCours)).isEqualTo(a.id());
        assertThat(lancementDuRun(enCours)).isEqualTo(lancementId);
        assertThat(statut(enCours)).isEqualTo(RunStatus.RUNNING);

        // un renvoi éventuel du run en cours ne part que vers l'agent figé (A), jamais vers B
        HORLOGE.decalage = Duration.ofSeconds(61);
        assertThat(remise.renvoyerNonRecus(b.id(), Set.of())).isEqualTo(1); // le run de B lui-même
        assertThat(fb.attendre(MessageAgent.Lancer.class, DELAI).runId()).isEqualTo(nouveau.getId());
        assertThat(remise.renvoyerNonRecus(a.id(), Set.of())).isEqualTo(1);
        assertThat(fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId()).isEqualTo(lancementId);

        // R4 : une sauvegarde de l'entité (lue avant, valeurs périmées) ne réécrit jamais les colonnes de remise
        Run perime = runs.findById(enCours.getId()).orElseThrow();
        perime.setAgent(agents.findById(b.id()).orElseThrow());
        perime.setLancementId(UUID.randomUUID().toString());
        perime.setRemisLe(null);
        perime.setRecuLe(Instant.now());
        perime.setDetails("sauvegarde complète d'une entité");
        runs.saveAndFlush(perime);
        assertThat(agentDuRun(enCours)).isEqualTo(a.id());
        assertThat(lancementDuRun(enCours)).isEqualTo(lancementId);
        Run apres = runs.findById(enCours.getId()).orElseThrow();
        assertThat(apres.getRemisLe()).isNotNull();
        assertThat(apres.getRecuLe()).isNull();
        assertThat(apres.getDetails()).isEqualTo("sauvegarde complète d'une entité");
    }

    // ------------------------------------------------------------------ outils

    private record Declare(Long id, String nom, String jeton) {
    }

    private Declare declarer(Integer runsMax) {
        String nom = "remise-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, runsMax, "test");
        return new Declare(cree.agent().getId(), nom, cree.jeton());
    }

    private FauxAgent connecter(Declare a) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.direBonjour(a.nom(), "1.0.0");
        sonder("agent connecté ici", () -> registre.estConnecteIci(a.id()));
        finDuBonjour(a, fa);
        return fa;
    }

    /**
     * Attend que le serveur ait fini de traiter le BONJOUR (remise comprise, faite APRÈS le BIENVENUE) : les messages
     * d'une session sont traités dans l'ordre, donc un BATTEMENT traité (dernier contact réécrit) le prouve. Sans cela,
     * la remise du BONJOUR pourrait prendre les runs que le test crée ensuite.
     */
    private void finDuBonjour(Declare a, FauxAgent fa) throws Exception {
        Instant avant = agents.findById(a.id()).orElseThrow().getDernierContact();
        long fin = System.nanoTime() + DELAI.toNanos();
        while (true) {
            fa.battre(0);
            long tour = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < tour) {
                Instant contact = agents.findById(a.id()).orElseThrow().getDernierContact();
                if (contact != null && !contact.equals(avant)) {
                    return;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            if (System.nanoTime() > fin) {
                fail("BONJOUR de l'agent " + a.nom() + " non traité en " + DELAI);
            }
        }
    }

    /** Ferme la connexion et attend que le serveur l'ait traitée (agent plus connecté ici, base à jour). */
    private void deconnecter(Declare a, FauxAgent fa) throws Exception {
        SessionAgent s = registre.session(a.id()).orElseThrow();
        fa.close();
        sonder("session terminée côté serveur", s::estTerminee);
        assertThat(registre.estConnecteIci(a.id())).isFalse();
    }

    /**
     * LANCER reçus et pas encore consommés, après un aller-retour : un message marqueur envoyé par le serveur sur la
     * même session arrive après tout ce qui a été envoyé avant lui (ordre d'une connexion WebSocket).
     */
    private List<MessageAgent> lancersEnAttente(Declare a, FauxAgent fa) throws Exception {
        String marqueur = "marqueur-" + SEQ.incrementAndGet();
        assertThat(registre.envoyer(a.id(), new MessageAgent.Acquitte(marqueur))).isTrue();
        while (!fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId().equals(marqueur)) {
            // marqueur plus ancien : on continue
        }
        return fa.recus().stream().filter(m -> m instanceof MessageAgent.Lancer).toList();
    }

    private static MessageAgent.Bonjour bonjour(String nom, List<String> enCours) {
        return new MessageAgent.Bonjour(nom, "1.0.0", 1, "21.0.5", "Linux 6.1", "hote-" + nom, Instant.now(),
                enCours, List.of());
    }

    private Job jobAgent(Long agentId, String payload, Integer timeout) {
        Application app = new Application();
        app.setCode("REM" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App remise agents");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-remise-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload(payload);
        if (timeout != null) {
            job.setTimeoutSeconds(timeout);
        }
        job.setAgent(agents.findById(agentId).orElseThrow());
        return jobs.save(job);
    }

    private Run runPending(Job job) {
        Chain chain = new Chain();
        chain.setApplication(JobsDeTest.applicationDe(chains, job));
        chain.setName("chaine-remise-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2033, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
    }

    private RunStatus statut(Run run) {
        return runs.statutDe(run.getId());
    }

    private Long agentDuRun(Run run) {
        return jdbc.queryForObject("select agent_id from run where id = ?", Long.class, run.getId());
    }

    private String lancementDuRun(Run run) {
        return jdbc.queryForObject("select lancement_id from run where id = ?", String.class, run.getId());
    }

    private static <T> List<T> enParallele(int n, Callable<T> tache) throws Exception {
        CyclicBarrier depart = new CyclicBarrier(n);
        ExecutorService fils = Executors.newFixedThreadPool(n);
        try {
            List<Future<T>> futurs = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                futurs.add(fils.submit(() -> {
                    depart.await();
                    return tache.call();
                }));
            }
            List<T> resultats = new ArrayList<>();
            for (Future<T> f : futurs) {
                resultats.add(f.get(10, TimeUnit.SECONDS));
            }
            return resultats;
        } finally {
            fils.shutdownNow();
        }
    }

    private static void sonder(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + DELAI.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) {
                fail("Condition non atteinte en " + DELAI + " : " + quoi);
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    /** Horloge système décalée d'une durée réglable par le test. */
    static final class HorlogeReglable extends Clock {
        volatile Duration decalage = Duration.ZERO;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.offset(Clock.system(zone), decalage);
        }

        @Override
        public Instant instant() {
            return Instant.now().plus(decalage);
        }
    }
}
