package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.moteur.GardeAgentsRedis;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.executors.AgentExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Agents d'exécution sur le magasin (mode redis, magasin mémoire) avec un vrai serveur WebSocket : remise commitée avant le
 * LANCER, renvoi du même lancement sans RECU, FINI idempotent et acquitté, retry, plafond runs_max, agent hors ligne, ARRETER.
 * Les runs vivent dans le magasin : la table run n'est jamais touchée.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire",
                "scheduler.agents.relecture-ms=200", "scheduler.agents.renvoi-secondes=1"})
class AgentRedisTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final AtomicLong IDS = new AtomicLong(1_000_000_400_000L);
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String PAYLOAD = "{\"script\": \"/opt/scripts/nuit.sh\", \"args\": [\"-x\"]}";

    @LocalServerPort int port;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired RemiseDesRuns remise;
    @Autowired MagasinExecutions magasin;
    @Autowired MagasinAgents magasinAgents;
    @Autowired GardeAgentsRedis garde;
    @Autowired AgentExecutor executeur;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;
    @Autowired RunRepository runs;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
    }

    private record Decl(Long id, String nom, String jeton) {
    }

    private Decl declarer(int runsMax) {
        String nom = "redis-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, runsMax, "test");
        return new Decl(cree.agent().getId(), nom, cree.jeton());
    }

    private FauxAgent connecter(Decl a) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.direBonjour(a.nom(), "1.0.0");
        sonder("agent connecté ici", () -> registre.estConnecteIci(a.id()));
        return fa;
    }

    /** Run AGENT prêt dans la file de l'agent : {production, run}. */
    private long[] pret(Decl a, int retries) {
        Environment env = new Environment();
        env.setCode("RAG" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        env = environments.save(env);
        Chain chain = chains.save(chaine(env));
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-redis-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload(PAYLOAD);
        job.setRetryCount(retries);
        job.setRetryDelaySeconds(0);
        job.setAgent(agents.findById(a.id()).orElseThrow());
        job = jobs.save(job);
        ChainStep etape = new ChainStep();
        etape.setChain(chain);
        etape.setJob(job);
        etape.setName("etape-" + SEQ.incrementAndGet());
        etape = etapes.save(etape);
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, chain.getId(), LocalDate.of(2034, 1, 1).plusDays(SEQ.get()), 0,
                ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, etape.getId(), job.getId(), JobType.AGENT, RunStatus.WAITING, 0, null, null, null,
                        null, null, false, null)));
        magasinAgents.preparerPourAgent(p, r, 1, a.id(), Instant.now());
        return new long[]{p, r};
    }

    private static Chain chaine(Environment env) {
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName("chaine-redis-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        return c;
    }

    private EtatRun etat(long[] x) {
        return magasin.run(x[0], x[1]).orElseThrow();
    }

    @Test
    void remiseCommiteeAvantLeLancerSansToucherLaTableRun() throws Exception {
        Decl a = declarer(5);
        FauxAgent fa = connecter(a);
        long[] x = pret(a, 0);
        remise.signaler(a.id());
        MessageAgent.Lancer l = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(l.runId()).isEqualTo(x[1]);
        assertThat(etat(x).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(magasinAgents.lancement(x[0], x[1]).orElseThrow().lancementId()).isEqualTo(l.lancementId());
        assertThat(runs.findById(x[1])).isEmpty();
    }

    @Test
    void sansReceptionLeMemeLancementEstRenvoyeEtPlusApresRecu() throws Exception {
        Decl a = declarer(5);
        FauxAgent fa = connecter(a);
        long[] x = pret(a, 0);
        remise.signaler(a.id());
        MessageAgent.Lancer premier = fa.attendre(MessageAgent.Lancer.class, DELAI);
        MessageAgent.Lancer renvoi = fa.attendre(MessageAgent.Lancer.class, DELAI); // après renvoi-secondes sans RECU
        assertThat(renvoi.lancementId()).isEqualTo(premier.lancementId());
        fa.envoyer(new MessageAgent.Recu(premier.lancementId()));
        sonder("RECU posé", () -> magasinAgents.lancement(x[0], x[1]).orElseThrow().recuLe() != null);
        Thread.sleep(2500); // plus de renvoi après RECU
        assertThat(fa.recus().stream().filter(m -> m instanceof MessageAgent.Lancer)).hasSize(0);
    }

    @Test
    void finiEstAppliqueIdempotentEtToujoursAcquitte() throws Exception {
        Decl a = declarer(5);
        FauxAgent fa = connecter(a);
        long[] x = pret(a, 0);
        remise.signaler(a.id());
        String lid = fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId();
        fa.envoyer(new MessageAgent.Fini(lid, 0, null, "ok", null));
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(lid);
        assertThat(etat(x).statut()).isEqualTo(RunStatus.DONE_OK);
        fa.envoyer(new MessageAgent.Fini(lid, 1, null, "rejoué", null)); // rejoué : sans effet, acquitté quand même
        assertThat(fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo(lid);
        assertThat(etat(x).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.aEvaluer(Instant.now().plusSeconds(1), 1000)).contains(x[0]); // la production est à réévaluer
    }

    @Test
    void echecAvecRetryRemetLeRunSousUnNouveauLancement() throws Exception {
        Decl a = declarer(5);
        FauxAgent fa = connecter(a);
        long[] x = pret(a, 1);
        remise.signaler(a.id());
        String premier = fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId();
        fa.envoyer(new MessageAgent.Fini(premier, 3, null, "boom", null));
        fa.attendre(MessageAgent.Acquitte.class, DELAI);
        assertThat(etat(x).statut()).isEqualTo(RunStatus.PENDING);
        magasin.relancerRetries(Instant.now().plusSeconds(5), 10); // le moteur le fait à chaque cycle
        MessageAgent.Lancer second = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(second.lancementId()).isNotEqualTo(premier);
        assertThat(etat(x).tentative()).isEqualTo(2);
        fa.envoyer(new MessageAgent.Fini(premier, 0, null, "tardif", null)); // ancien lancement : ignoré
        fa.attendre(MessageAgent.Acquitte.class, DELAI);
        assertThat(etat(x).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void runsMaxEstRespecte() throws Exception {
        Decl a = declarer(1);
        FauxAgent fa = connecter(a);
        long[] x = pret(a, 0);
        long[] y = pret(a, 0);
        remise.signaler(a.id());
        MessageAgent.Lancer premier = fa.attendre(MessageAgent.Lancer.class, DELAI);
        Thread.sleep(1000);
        assertThat(fa.recus().stream().filter(m -> m instanceof MessageAgent.Lancer)).isEmpty(); // un seul LANCER
        assertThat(garde.enCours(a.id())).isEqualTo(1);
        fa.envoyer(new MessageAgent.Fini(premier.lancementId(), 0, null, "ok", null));
        MessageAgent.Lancer suivant = fa.attendre(MessageAgent.Lancer.class, DELAI); // la place libérée est reprise
        assertThat(suivant.runId()).isNotEqualTo(premier.runId());
        assertThat(List.of(x[1], y[1])).contains(suivant.runId());
    }

    @Test
    void agentHorsLigneNeRecoitRienEtSesRunsAttendent() {
        Decl a = declarer(5);
        long[] x = pret(a, 0);
        assertThat(remise.remettre(a.id())).isZero();
        assertThat(etat(x).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(garde.enAttente(a.id())).isEqualTo(1);
    }

    @Test
    void agentSuspenduNeRecoitRien() throws Exception {
        Decl a = declarer(5);
        FauxAgent fa = connecter(a);
        agents.poserSuspension(a.id(), true);
        long[] x = pret(a, 0);
        assertThat(remise.remettre(a.id())).isZero();
        assertThat(etat(x).statut()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void arreterEstEnvoyeAvecLeLancementDuMagasin() throws Exception {
        Decl a = declarer(5);
        FauxAgent fa = connecter(a);
        long[] x = pret(a, 0);
        remise.signaler(a.id());
        String lid = fa.attendre(MessageAgent.Lancer.class, DELAI).lancementId();
        Run run = garde.construireRun(new RefRun(x[0], x[1])).orElseThrow();
        assertThat(executeur.abort(run)).isTrue();
        assertThat(fa.attendre(MessageAgent.Arreter.class, DELAI).lancementId()).isEqualTo(lid);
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
