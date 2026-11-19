package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.AgentOrdreEnAttente;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentOrdreEnAttenteRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.web.ConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * Actions opérateur sur les runs AGENT (spec §7.3) : arrêt différé (ARRETER envoyé après commit, ou mis en file pour un
 * agent hors ligne), relances refusées (409) tant qu'un script tourne sur l'agent, forçage inchangé.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "scheduler.agents.relecture-ms=3600000")
class AgentOperateurTest {

    private static final java.util.concurrent.atomic.AtomicInteger SEQ = new java.util.concurrent.atomic.AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);

    @LocalServerPort int port;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired RemiseDesRuns remise;
    @Autowired RunStateService runState;
    @Autowired OperatorService operateur;
    @Autowired AgentOrdreEnAttenteRepository ordres;
    @Autowired LeaseService lease;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository steps;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
        jdbc.update("update scheduler_lease set expires_at = ? where holder = ?",
                Timestamp.from(Instant.now().minusSeconds(1)), lease.instanceId());
    }

    private record Declare(Long id, String nom, String jeton) {
    }

    @Test
    void arreterAgentConnecteEnvoieArreter() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        String l = remettre(a, fa, run);

        Run apres = operateur.abortRun(run.getId(), "op");

        assertThat(apres.getStatus()).isEqualTo(RunStatus.ABORTED);
        assertThat(fa.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(l);
        assertThat(ordres.findByAgentIdOrderById(a.id())).isEmpty();
    }

    @Test
    void arreterAgentHorsLigneMetEnFileEtEnvoieALaReconnexion() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        String l = remettre(a, fa, run);
        fa.close();
        sonder("agent déconnecté", () -> !registre.estConnecteIci(a.id()));

        operateur.abortRun(run.getId(), "op");

        List<AgentOrdreEnAttente> file = ordres.findByAgentIdOrderById(a.id());
        assertThat(file).hasSize(1);
        assertThat(file.get(0).getType()).isEqualTo("ARRETER");
        assertThat(file.get(0).getLancementId()).isEqualTo(l);

        FauxAgent retour = connecter(a, List.of(l)); // le script tourne encore côté agent
        assertThat(retour.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(l);
        sonder("file vidée", () -> ordres.findByAgentIdOrderById(a.id()).isEmpty());
    }

    @Test
    void arreterQuiCroiseUneRemiseEnvoieQuandMemeArreter() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        Long runId = run.getId();

        // transaction de l'opérateur : le run est lu PENDING (cache de la session), puis la remise commite RUNNING
        // avant le CAS de l'arrêt
        TransactionTemplate tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(st -> {
            assertThat(runs.findById(runId).orElseThrow().getStatus()).isEqualTo(RunStatus.PENDING);
            remise.remettre(a.id());
            operateur.abortRun(runId, "op");
        });

        assertThat(runs.statutDe(runId)).isEqualTo(RunStatus.ABORTED);
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(fa.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(lancer.lancementId());
    }

    @Test
    void arreterPerduEstRenvoyeALaReconnexion() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        String l = remettre(a, fa, run);
        fa.close();
        sonder("agent déconnecté", () -> !registre.estConnecteIci(a.id()));
        // run ABORTED côté serveur, ARRETER perdu : ni envoi ni ordre en file
        assertThat(jdbc.update("update run set status = 'ABORTED' where id = ? and status = 'RUNNING'", run.getId()))
                .isEqualTo(1);
        assertThat(ordres.findByAgentIdOrderById(a.id())).isEmpty();

        FauxAgent retour = connecter(a, List.of(l)); // le script tourne encore côté agent

        assertThat(retour.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(l);
    }

    @Test
    void ordreEnFileEstSupprimeSansEnvoiSiLeLancementEstDejaTermine() throws Exception {
        Declare a = declarer();
        String l = UUID.randomUUID().toString();
        ordres.save(new AgentOrdreEnAttente(a.id(), "ARRETER", l));

        FauxAgent fa = connecter(a, List.of()); // l'agent ne connaît plus ce lancement

        sonder("file vidée", () -> ordres.findByAgentIdOrderById(a.id()).isEmpty());
        assertThat(fa.recus().stream().anyMatch(m -> m instanceof MessageAgent.Arreter)).isFalse();
    }

    @Test
    void ordreMisEnFileParUneAutreReplicaEstEnvoyeALaRelecture() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        String l = UUID.randomUUID().toString();
        ordres.save(new AgentOrdreEnAttente(a.id(), "ARRETER", l)); // inséré par une autre réplique

        remise.relire();

        assertThat(fa.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(l);
        assertThat(ordres.findByAgentIdOrderById(a.id())).isEmpty();
    }

    @Test
    void finiArreteApresAbortSansEffet() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        String l = remettre(a, fa, run);
        operateur.abortRun(run.getId(), "op");
        assertThat(fa.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(l);

        fa.envoyer(new MessageAgent.Fini(l, 143, Instant.now(), "interrompu", MessageAgent.Fini.Motif.ARRETE));

        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(l);
        assertThat(runs.statutDe(run.getId())).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void relancerLaProductionRefusee409TantQuUnRunAgentTourne() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        remettre(a, fa, run);
        Long productionId = run.getProduction().getId();

        assertThatThrownBy(() -> operateur.rerunProduction(productionId, "op"))
                .isInstanceOf(ConflictException.class)
                .hasMessage("Relance impossible : un script tourne encore sur l'agent " + a.nom() + " (run "
                        + run.getId() + "), arrêtez d'abord le run");
        assertThat(runs.statutDe(run.getId())).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void relancerLeRunRefusee409() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Job job = jobAgent(a.id());
        Chain chain = chain(job);
        ChainStep etape = etape(chain, job);
        Production p = production(chain);
        Run enEchec = runDansEtape(p, etape, RunStatus.DONE_KO);
        Run enCours = runDansEtape(p, etape, RunStatus.PENDING);
        remettre(a, fa, enCours);

        assertThatThrownBy(() -> operateur.rerunRun(enEchec.getId(), "op"))
                .isInstanceOf(ConflictException.class)
                .hasMessage("Relance impossible : un script tourne encore sur l'agent " + a.nom() + " (run "
                        + enCours.getId() + "), arrêtez d'abord le run");

        // une autre étape de la même production n'est pas concernée
        ChainStep autre = etape(chain, jobAgent(a.id()));
        Run ailleurs = runDansEtape(p, autre, RunStatus.DONE_KO);
        assertThat(operateur.rerunRun(ailleurs.getId(), "op").getStatus()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void forcerOkRefuseSurRunAgentRunning() throws Exception {
        Declare a = declarer();
        FauxAgent fa = connecter(a, List.of());
        Run run = runPending(jobAgent(a.id()), null);
        remettre(a, fa, run);

        assertThatThrownBy(() -> operateur.forceOk(run.getId(), "op")).isInstanceOf(ConflictException.class);
        assertThatThrownBy(() -> operateur.resumeProduction(run.getProduction().getId(), "op"))
                .isInstanceOf(ConflictException.class);
        assertThat(runs.statutDe(run.getId())).isEqualTo(RunStatus.RUNNING);
    }

    // ------------------------------------------------------------------ outils

    private Declare declarer() {
        String nom = "operateur-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, null, "test");
        return new Declare(cree.agent().getId(), nom, cree.jeton());
    }

    private FauxAgent connecter(Declare a, List<String> enCours) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.envoyer(new MessageAgent.Bonjour(a.nom(), "1.0.0", 1, "21.0.5", "Linux 6.1", "hote", Instant.now(),
                enCours, List.of()));
        fa.attendre(MessageAgent.Bienvenue.class, DELAI);
        sonder("agent connecté ici", () -> registre.estConnecteIci(a.id()));
        // BONJOUR traité : un battement traité (dernier contact réécrit) le prouve
        Instant avant = agents.findById(a.id()).orElseThrow().getDernierContact();
        long fin = System.nanoTime() + DELAI.toNanos();
        while (true) {
            fa.envoyer(new MessageAgent.Battement(Instant.now(), 0));
            long tour = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < tour) {
                Instant contact = agents.findById(a.id()).orElseThrow().getDernierContact();
                if (contact != null && !contact.equals(avant)) {
                    return fa;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            if (System.nanoTime() > fin) {
                fail("Messages de l'agent " + a.nom() + " non traités");
            }
        }
    }

    private String remettre(Declare a, FauxAgent fa, Run run) throws InterruptedException {
        remise.remettre(a.id());
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(run.getId());
        return lancer.lancementId();
    }

    private Job jobAgent(Long agentId) {
        Application app = new Application();
        app.setCode("OPE" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App opérateur agents");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-operateur-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/scripts/traitement.sh\"}");
        job.setAgent(agents.findById(agentId).orElseThrow());
        return jobs.save(job);
    }

    private Chain chain(Job job) {
        Chain chain = new Chain();
        chain.setApplication(JobsDeTest.applicationDe(chains, job));
        chain.setName("chaine-operateur-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        return chains.save(chain);
    }

    private ChainStep etape(Chain chain, Job job) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName("etape-" + SEQ.incrementAndGet());
        s.setOrderHint(SEQ.get());
        return steps.save(s);
    }

    private Production production(Chain chain) {
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2036, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        return productions.save(p);
    }

    private Run runDansEtape(Production p, ChainStep etape, RunStatus statut) {
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(etape);
        r.setJob(etape.getJob());
        r.setStatus(statut);
        r.setAttempt(0);
        return runs.save(r);
    }

    private Run runPending(Job job, ChainStep etape) {
        Production p = production(chain(job));
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(etape);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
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
}
