package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.ResultatsAgent;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.agent.protocole.MessageAgent.Fini;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.ClockService;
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
import java.util.UUID;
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
 * Résultats d'agent (spec §7, §7.3, §7.4) : {@code FINI} appliqué par CAS sur {@code RUNNING} ET le {@code lancementId},
 * relances selon le motif, {@code ACQUITTE} toujours renvoyé, résultats du {@code BONJOUR} appliqués avant la remise,
 * {@code DEMARRE}, heures corrigées du décalage d'horloge de l'agent, sortie masquée.
 *
 * <p>Vrai serveur, vrais clients ({@link FauxAgent}), horloge du serveur réglable. La relecture « filet » est repoussée à
 * une heure : seules les remises demandées par le test (ou le signal qui suit un {@code FINI} appliqué) envoient des
 * {@code LANCER}. Aucune attente fixe : chaque attente est un sondage borné.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "scheduler.agents.relecture-ms=3600000")
class AgentResultatsTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String PAYLOAD = "{\"script\": \"/opt/scripts/traitement.sh\"}";
    private static final String MOTIF_REFUSE = "script refusé par l'agent : ";
    private static final String MOTIF_INTERROMPU = "interrompu par l'arrêt de l'agent ou de la machine";

    /** Horloge du serveur, décalable par les tests (remise à zéro après chaque test). */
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
    @Autowired ResultatsAgent resultats;
    @Autowired RunStateService runState;
    @Autowired RunScheduler runScheduler;
    @Autowired LeaseService lease;
    @Autowired ClockService horloge;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository steps;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired VariableRepository variables;
    @Autowired JdbcTemplate jdbc;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
        HORLOGE.decalage = Duration.ZERO;
        jdbc.update("update scheduler_lease set expires_at = ? where holder = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), lease.instanceId());
    }

    // ------------------------------------------------------------------ FINI

    @Test
    void finiOkPasseDoneOkEtAcquitte() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), 0, 0));
        String l = remettre(a, fa, run);

        fa.envoyer(new Fini(l, 0, Instant.now(), "sauvegarde terminée", null));

        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu.getExitCode()).isZero();
        assertThat(lu.getDetails()).isEqualTo("sauvegarde terminée");
        assertThat(lu.getEndedAt()).isNotNull();
        assertThat(lu.getAttempt()).isEqualTo(1);
    }

    @Test
    void finiRejoueUnSeulChangementDeuxAcquittements() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), 1, 3600); // relance à une heure : le run reste PENDING

        // FINI en échec reçu deux fois : une relance, puis plus rien (surtout pas DONE_KO)
        Run run = runPending(job);
        String l = remettre(a, fa, run);
        fa.envoyer(new Fini(l, 1, Instant.now(), "échec", null));
        fa.envoyer(new Fini(l, 1, Instant.now(), "échec", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        Run relance = runs.findById(run.getId()).orElseThrow();
        assertThat(relance.getStatus()).isEqualTo(RunStatus.PENDING);
        assertThat(relance.getAttempt()).isEqualTo(1);
        assertThat(relance.getNextAttemptAt()).isNotNull();
        assertThat(relance.getExitCode()).isEqualTo(1);

        // FINI réussi reçu deux fois : l'heure de fin est celle du premier
        Run run2 = runPending(job);
        String l2 = remettre(a, fa, run2);
        fa.envoyer(new Fini(l2, 0, Instant.now().minusSeconds(5), "premier", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l2);
        Run fini = runs.findById(run2.getId()).orElseThrow();
        fa.envoyer(new Fini(l2, 1, Instant.now(), "second", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l2);
        Run apres = runs.findById(run2.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(apres.getEndedAt()).isEqualTo(fini.getEndedAt());
        assertThat(apres.getDetails()).isEqualTo("premier");
    }

    @Test
    void deuxFiniConcurrentsUnSeulChangement() throws Exception {
        Declare a = declarer();
        Job job = jobAgent(a.id(), 1, 3600);
        Run run = runPending(job);
        String l = UUID.randomUUID().toString();
        assertThat(runState.remettreAgent(run.getId(), a.id(), l)).isTrue();

        // deux applications simultanées du même échec (BONJOUR rejoué sur une réplique, FINI tardif sur l'autre)
        CyclicBarrier depart = new CyclicBarrier(2);
        ExecutorService fils = Executors.newFixedThreadPool(2);
        try {
            Fini f = new Fini(l, 1, Instant.now(), "échec", null);
            Future<Boolean> f1 = fils.submit(() -> { depart.await(); return resultats.appliquer(a.id(), f); });
            Future<Boolean> f2 = fils.submit(() -> { depart.await(); return resultats.appliquer(a.id(), f); });
            boolean r1 = f1.get(10, TimeUnit.SECONDS);
            boolean r2 = f2.get(10, TimeUnit.SECONDS);
            assertThat(r1 ^ r2).as("exactement une application").isTrue();
        } finally {
            fils.shutdownNow();
        }
        assertThat(statut(run)).as("une relance, pas une relance puis un échec").isEqualTo(RunStatus.PENDING);
    }

    @Test
    void finiDUnAncienLancementIgnoreMaisAcquitte() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), 1, 0)); // relance immédiate
        String l1 = remettre(a, fa, run);

        fa.envoyer(new Fini(l1, 2, Instant.now(), "échec", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l1);
        // la relance part aussitôt (signal après le FINI appliqué), sous un nouveau lancementId
        MessageAgent.Lancer relance = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(relance.runId()).isEqualTo(run.getId());
        String l2 = relance.lancementId();
        assertThat(l2).isNotEqualTo(l1);

        // FINI tardif de la première tentative, puis FINI d'un lancement inconnu : rien ne change, acquittés quand même
        fa.envoyer(new Fini(l1, 0, Instant.now(), "tardif", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l1);
        String inconnu = UUID.randomUUID().toString();
        fa.envoyer(new Fini(inconnu, 0, Instant.now(), null, null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(inconnu);
        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu.getLancementId()).isEqualTo(l2);
        assertThat(lu.getAttempt()).isEqualTo(2);

        fa.envoyer(new Fini(l2, 0, Instant.now(), "ok", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l2);
        assertThat(statut(run)).isEqualTo(RunStatus.DONE_OK);
        assertThat(runs.findById(run.getId()).orElseThrow().getDetails()).isEqualTo("ok");
    }

    @Test
    void codeNonNulRelanceSelonRetryCount() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);

        // retryCount = 1 : une relance, puis DONE_KO
        Run run = runPending(jobAgent(a.id(), 1, 0));
        String l1 = remettre(a, fa, run);
        fa.envoyer(new Fini(l1, 3, Instant.now(), "erreur 1", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l1);
        MessageAgent.Lancer relance = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(relance.runId()).isEqualTo(run.getId());
        fa.envoyer(new Fini(relance.lancementId(), 3, Instant.now(), "erreur 2", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(relance.lancementId());
        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu.getAttempt()).isEqualTo(2);
        assertThat(lu.getExitCode()).isEqualTo(3);
        assertThat(lu.getDetails()).isEqualTo("erreur 2");
        assertThat(lu.getEndedAt()).isNotNull();

        // retryCount = 0 : DONE_KO direct, aucune relance ; sortie vide => « exit code N » comme SHELL
        Run sansRelance = runPending(jobAgent(a.id(), 0, 0));
        String l = remettre(a, fa, sansRelance);
        fa.envoyer(new Fini(l, 2, Instant.now(), null, null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        assertThat(statut(sansRelance)).isEqualTo(RunStatus.DONE_KO);
        assertThat(runs.findById(sansRelance.getId()).orElseThrow().getDetails()).isEqualTo("exit code 2");
        assertThat(lancersEnAttente(a, fa)).isEmpty();
    }

    @Test
    void delaiRelance() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), 1, 0));
        String l1 = remettre(a, fa, run);

        fa.envoyer(new Fini(l1, 124, Instant.now(), "trop long", Fini.Motif.DELAI));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l1);
        MessageAgent.Lancer relance = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(relance.runId()).isEqualTo(run.getId());

        fa.envoyer(new Fini(relance.lancementId(), 124, Instant.now(), "trop long", Fini.Motif.DELAI));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(relance.lancementId());
        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu.getExitCode()).isEqualTo(124);
        assertThat(lu.getDetails()).startsWith("délai du job dépassé").contains("trop long");
    }

    @Test
    void refuseEtInterrompuSansRelance() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), 3, 0); // trois relances permises, aucune ne doit partir
        Run refuse = runPending(job);
        Run interrompu = runPending(job);
        assertThat(remise.remettre(a.id())).isEqualTo(2);
        String lRefuse = null;
        String lInterrompu = null;
        for (int i = 0; i < 2; i++) {
            MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
            if (lancer.runId() == refuse.getId()) {
                lRefuse = lancer.lancementId();
            } else {
                lInterrompu = lancer.lancementId();
            }
        }

        fa.envoyer(new Fini(lRefuse, 126, Instant.now(), "chemin hors du répertoire autorisé", Fini.Motif.REFUSE));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(lRefuse);
        fa.envoyer(new Fini(lInterrompu, -1, Instant.now(), null, Fini.Motif.INTERROMPU));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(lInterrompu);

        Run r = runs.findById(refuse.getId()).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).isEqualTo(MOTIF_REFUSE + "chemin hors du répertoire autorisé");
        assertThat(r.getExitCode()).isEqualTo(126);
        Run i = runs.findById(interrompu.getId()).orElseThrow();
        assertThat(i.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(i.getDetails()).startsWith(MOTIF_INTERROMPU);
        assertThat(remise.remettre(a.id())).isZero();
        assertThat(lancersEnAttente(a, fa)).isEmpty();
    }

    @Test
    void arreteNeChangeRienMaisAcquitte() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), 3, 0));
        String l = remettre(a, fa, run);
        assertThat(runState.casRun(run.getId(), RunStatus.RUNNING, RunStatus.ABORTED)).isTrue(); // « Arrêter »

        fa.envoyer(new Fini(l, 143, Instant.now(), "tué", Fini.Motif.ARRETE));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.ABORTED);
        assertThat(lu.getDetails()).isNull();
        assertThat(lancersEnAttente(a, fa)).isEmpty();
    }

    @Test
    void finSortieMasqueLesSecretsEtBornee() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a.id(), 0, 0);
        String secret = "s3cr3t-" + UUID.randomUUID();
        Run run = runPending(job);
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(run.getProduction().getChain().getId());
        v.setName("MOT_DE_PASSE");
        v.setValue(secret);
        v.setSecret(true);
        variables.save(v);

        String l = remettre(a, fa, run);
        fa.envoyer(new Fini(l, 0, Instant.now(), "connexion avec " + secret + " réussie", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        String details = runs.findById(run.getId()).orElseThrow().getDetails();
        assertThat(details).isEqualTo("connexion avec *** réussie").doesNotContain(secret);

        // sortie trop longue (agent non conforme) : bornée à 24 000 caractères côté serveur aussi
        Run long_ = runPending(job);
        String l2 = remettre(a, fa, long_);
        fa.envoyer(new Fini(l2, 0, Instant.now(), "A".repeat(6_000) + "B".repeat(24_000), null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l2);
        assertThat(runs.findById(long_.getId()).orElseThrow().getDetails())
                .isEqualTo("B".repeat(24_000));
    }

    // ------------------------------------------------------------------ BONJOUR

    @Test
    void resultatsDuBonjourAppliquesEtChaineAvance() throws Exception {
        Declare a = declarer();
        Declare autre = declarer(); // jamais connecté : l'étape suivante reste PENDING
        Fixture f = new Fixture();
        ChainStep etapeA = f.etape("A", jobAgent(a.id(), 0, 0));
        ChainStep etapeB = f.etape("B", jobAgent(autre.id(), 0, 0));
        f.dep(etapeB, etapeA);
        Run runA = f.run(etapeA, RunStatus.PENDING);
        Run runB = f.run(etapeB, RunStatus.WAITING);
        String l = UUID.randomUUID().toString();
        assertThat(runState.remettreAgent(runA.getId(), a.id(), l)).isTrue();

        // l'agent revient après une coupure avec le résultat non acquitté
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.envoyer(new MessageAgent.Bonjour(a.nom(), "1.0.0", 1, "21.0.5", "Linux 6.1", "hote", Instant.now(),
                List.of(), List.of(new Fini(l, 0, Instant.now().minusSeconds(30), "fait pendant la coupure", null))));
        fa.attendre(MessageAgent.Bienvenue.class, DELAI);
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        assertThat(statut(runA)).isEqualTo(RunStatus.DONE_OK);
        assertThat(runs.findById(runA.getId()).orElseThrow().getDetails()).isEqualTo("fait pendant la coupure");

        toutTraite(a, fa, Duration.ZERO); // BONJOUR traité jusqu'au bout (renvois et remise compris)
        runScheduler.advanceEnChaine();
        assertThat(statut(runB)).as("l'étape suivante est prête").isEqualTo(RunStatus.PENDING);
        assertThat(lancersEnAttente(a, fa)).isEmpty();
    }

    @Test
    void unResultatDuBonjourEstConnuDeLAgentDoncJamaisRenvoye() throws Exception {
        Declare a = declarer();
        Run run = runPending(jobAgent(a.id(), 0, 0));
        String l = UUID.randomUUID().toString();
        assertThat(runState.remettreAgent(run.getId(), a.id(), l)).isTrue();
        // remis il y a deux minutes, sans RECU : sans le résultat dans le BONJOUR, le LANCER serait renvoyé
        jdbc.update("update run set remis_le = ? where id = ?",
                Timestamp.from(horloge.now().minusSeconds(120)), run.getId());

        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        // résultat qui ne change rien (ARRETE) : le run reste RUNNING, mais l'agent connaît ce lancement
        fa.envoyer(new MessageAgent.Bonjour(a.nom(), "1.0.0", 1, "21.0.5", "Linux 6.1", "hote", Instant.now(),
                List.of(), List.of(new Fini(l, 143, Instant.now(), null, Fini.Motif.ARRETE))));
        fa.attendre(MessageAgent.Bienvenue.class, DELAI);
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        toutTraite(a, fa, Duration.ZERO); // BONJOUR traité jusqu'au bout (renvois compris)
        assertThat(lancersEnAttente(a, fa)).isEmpty();
        assertThat(statut(run)).isEqualTo(RunStatus.RUNNING);
    }

    // ------------------------------------------------------------------ DEMARRE et horloge

    @Test
    void heureDeFinCorrigeeDuDecalage() throws Exception {
        Duration avance = Duration.ofHours(1); // horloge de l'agent en avance d'une heure
        Declare a = declarer();
        FauxAgent fa = connecter(a, avance);
        Run run = runPending(jobAgent(a.id(), 0, 0));
        Instant s0 = horloge.now();
        String l = remettre(a, fa, run);

        // le résultat remonte deux heures plus tard (coupure) : il garde ses vraies heures
        HORLOGE.decalage = Duration.ofHours(2);
        fa.envoyer(new MessageAgent.Demarre(l, 4242L, s0.plus(Duration.ofMinutes(5)).plus(avance)));
        sonder("DEMARRE enregistré", () -> "pid:4242".equals(runs.findById(run.getId()).orElseThrow().getOutputRef()));
        fa.envoyer(new Fini(l, 0, s0.plus(Duration.ofMinutes(30)).plus(avance), "ok", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);

        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(Duration.between(s0.plus(Duration.ofMinutes(5)), lu.getStartedAt()).abs())
                .isLessThan(Duration.ofSeconds(2));
        assertThat(Duration.between(s0.plus(Duration.ofMinutes(30)), lu.getEndedAt()).abs())
                .isLessThan(Duration.ofSeconds(2));
        assertThat(lu.getOutputRef()).isEqualTo("pid:4242");
    }

    @Test
    void demarreDUnAutreLancementOuDUnRunTermineIgnore() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a);
        Run run = runPending(jobAgent(a.id(), 0, 0));
        String l = remettre(a, fa, run);
        Instant debut = runs.findById(run.getId()).orElseThrow().getStartedAt();

        fa.envoyer(new MessageAgent.Demarre(UUID.randomUUID().toString(), 1L, Instant.now().minusSeconds(600)));
        fa.envoyer(new Fini(l, 0, Instant.now(), "ok", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        fa.envoyer(new MessageAgent.Demarre(l, 2L, Instant.now().minusSeconds(600))); // après la fin : ignoré
        toutTraite(a, fa, Duration.ZERO);

        Run lu = runs.findById(run.getId()).orElseThrow();
        assertThat(lu.getStartedAt()).isEqualTo(debut);
        assertThat(lu.getOutputRef()).isNull();
    }

    // ------------------------------------------------------------------ outils

    private record Declare(Long id, String nom, String jeton) {
    }

    private Declare declarer() {
        String nom = "resultats-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, null, "test");
        return new Declare(cree.agent().getId(), nom, cree.jeton());
    }

    private FauxAgent connecter(Declare a) throws Exception {
        return connecter(a, Duration.ZERO);
    }

    /** Agent dont l'horloge a {@code avance} d'avance sur celle du serveur (BONJOUR et battements horodatés ainsi). */
    private FauxAgent connecter(Declare a, Duration avance) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.envoyer(new MessageAgent.Bonjour(a.nom(), "1.0.0", 1, "21.0.5", "Linux 6.1", "hote",
                HORLOGE.instant().plus(avance), List.of(), List.of()));
        fa.attendre(MessageAgent.Bienvenue.class, DELAI);
        sonder("agent connecté ici", () -> registre.estConnecteIci(a.id()));
        toutTraite(a, fa, avance); // BONJOUR traité, remise comprise
        return fa;
    }

    /**
     * Attend que le serveur ait traité tout ce que l'agent a envoyé jusqu'ici : les messages d'une session sont
     * traités dans l'ordre, donc un BATTEMENT traité (dernier contact réécrit) le prouve.
     */
    private void toutTraite(Declare a, FauxAgent fa, Duration avance) throws Exception {
        Instant avant = agents.findById(a.id()).orElseThrow().getDernierContact();
        long fin = System.nanoTime() + DELAI.toNanos();
        while (true) {
            fa.envoyer(new MessageAgent.Battement(HORLOGE.instant().plus(avance), 0));
            long tour = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < tour) {
                Instant contact = agents.findById(a.id()).orElseThrow().getDernierContact();
                if (contact != null && !contact.equals(avant)) {
                    return;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            if (System.nanoTime() > fin) {
                fail("Messages de l'agent " + a.nom() + " non traités en " + DELAI);
            }
        }
    }

    /**
     * Remise du run à l'agent connecté : rend le lancementId du LANCER reçu. La remise peut aussi être faite par le
     * signal qui suit un FINI appliqué (fil {@code agents-remise}) : on attend le LANCER, quel que soit le chemin.
     */
    private String remettre(Declare a, FauxAgent fa, Run run) throws InterruptedException {
        remise.remettre(a.id());
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());
        return lancer.lancementId();
    }

    /** LANCER reçus et non consommés, après un aller-retour (marqueur envoyé sur la même session). */
    private List<MessageAgent> lancersEnAttente(Declare a, FauxAgent fa) throws InterruptedException {
        String marqueur = "marqueur-" + SEQ.incrementAndGet();
        assertThat(registre.envoyer(a.id(), new MessageAgent.Acquitte(marqueur))).isTrue();
        while (!fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId().equals(marqueur)) {
            // acquittement plus ancien : on continue
        }
        return fa.recus().stream().filter(m -> m instanceof MessageAgent.Lancer).toList();
    }

    private Job jobAgent(Long agentId, int relances, int delaiRelance) {
        Application app = new Application();
        app.setCode("RES" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App résultats agents");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-resultats-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload(PAYLOAD);
        job.setRetryCount(relances);
        job.setRetryDelaySeconds(delaiRelance);
        job.setAgent(agents.findById(agentId).orElseThrow());
        return jobs.save(job);
    }

    private Run runPending(Job job) {
        Chain chain = new Chain();
        chain.setApplication(JobsDeTest.applicationDe(chains, job));
        chain.setName("chaine-resultats-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2034, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
    }

    /** Chaîne à étapes et dépendances, production RUNNING. */
    private final class Fixture {
        final Chain chain;
        final Production production;
        int ordre;

        Fixture() {
            Application app = new Application();
            app.setCode("RESF" + SEQ.incrementAndGet() + "_" + System.nanoTime());
            app.setName("App résultats chaîne");
            app = applications.save(app);
            Chain c = new Chain();
            c.setApplication(app);
            c.setName("chaine-resultats-f-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
            chain = chains.save(c);
            Production p = new Production();
            p.setChain(chain);
            p.setDateProduction(LocalDate.of(2035, 1, 1).plusDays(SEQ.incrementAndGet()));
            p.setStatus(ProductionStatus.RUNNING);
            p.setStartedAt(Instant.now().minusSeconds(600));
            production = productions.save(p);
        }

        ChainStep etape(String nom, Job job) {
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(job);
            s.setName(nom);
            s.setOrderHint(ordre++);
            return steps.save(s);
        }

        void dep(ChainStep etape, ChainStep prerequis) {
            ChainDependency d = new ChainDependency();
            d.setStep(etape);
            d.setDependsOnStep(prerequis);
            d.setCondition(DependencyCondition.ON_SUCCESS);
            dependances.save(d);
        }

        Run run(ChainStep etape, RunStatus statut) {
            Run r = new Run();
            r.setProduction(production);
            r.setChainStep(etape);
            r.setJob(etape.getJob());
            r.setStatus(statut);
            r.setAttempt(0);
            r.setScheduledAt(Instant.now().minusSeconds(600));
            return runs.save(r);
        }
    }

    private RunStatus statut(Run run) {
        return runs.statutDe(run.getId());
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
