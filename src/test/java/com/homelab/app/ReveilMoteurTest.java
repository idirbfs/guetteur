package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.AlertService;
import com.homelab.app.scheduler.ReveilMoteur;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.repository.ChainDependencyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Réveil immédiat du moteur : un run qui se termine hors du tick (thread d'exécuteur) demande un avancement aussitôt ;
 * les transitions faites par l'avancement lui-même ne réveillent rien ; une rafale ne déclenche qu'un avancement.
 * (Le profil de test désactive le moteur : le bean réel n'existe pas, un réveil factice compte les avancements.)
 */
@SpringBootTest
class ReveilMoteurTest {

    static final AtomicInteger AVANCEMENTS = new AtomicInteger();
    static volatile ReveilMoteur.Resultat reponse = ReveilMoteur.Resultat.AVANCE;

    @TestConfiguration
    static class Config {
        @Bean(initMethod = "demarrer", destroyMethod = "arreter")
        ReveilMoteur reveilDeTest() {
            return new ReveilMoteur(() -> {
                AVANCEMENTS.incrementAndGet();
                return reponse;
            }, 20);
        }
    }

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired RunStateService runState;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired ClockService clock;
    @Autowired SchedulerProperties properties;
    @Autowired SchedulerMetrics metrics;
    @Autowired AlertService alerts;

    private void attendre(int attendu, long maxMs) throws InterruptedException {
        long fin = System.currentTimeMillis() + maxMs;
        while (AVANCEMENTS.get() < attendu && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
    }

    @Test
    void uneFinDExecutionDansUnThreadEtrangerReveilleLeMoteurSansAttendreLeTick() throws Exception {
        Run run = runRunning();
        int avant = AVANCEMENTS.get();
        long debut = System.nanoTime();

        // thread d'un exécuteur (SHELL, HTTP…, ou création de Job K8s qui échoue) : le run se termine
        Thread t = new Thread(() -> runState.markTerminal(run, RunStatus.DONE_OK, 0, null, "ok"));
        t.start();
        t.join();
        attendre(avant + 1, 2000);

        assertThat(AVANCEMENTS.get()).as("un avancement demandé par la fin du run").isGreaterThan(avant);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - debut)).as("bien avant le tick rapide de 2 s").isLessThan(1000);
    }

    @Test
    void lesTransitionsFaitesParLAvancementNeReveillentPas() throws Exception {
        // chaîne d'une étape dont l'exécuteur factice termine le run pendant l'avancement (même thread)
        Run run = runPending();
        RunExecutor termine = new RunExecutor() {
            @Override public JobType type() { return JobType.SHELL; }
            @Override public void dispatch(Run r) {
                runState.casRun(r.getId(), RunStatus.PENDING, RunStatus.RUNNING);
                runState.markTerminal(r, RunStatus.DONE_OK, 0, null, "ok");
            }
        };
        RunScheduler moteur = new RunScheduler(productionRepository, runRepository, dependencyRepository, List.of(termine),
                metrics, alerts, runState, clock, properties);
        Thread.sleep(150); // laisse passer d'éventuels réveils des tests précédents
        int avant = AVANCEMENTS.get();

        moteur.advanceEnChaine();
        Thread.sleep(300);

        assertThat(runRepository.findById(run.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(AVANCEMENTS.get()).as("la fin du run a eu lieu dans l'avancement : aucun réveil").isEqualTo(avant);
    }

    @Test
    void uneRafaleDeSignauxNeDeclencheQuePeuDAvancements() throws Exception {
        // déterministe : 1000 demandes en quelques millisecondes, bien en deçà de la fenêtre de regroupement de 200 ms
        AtomicInteger avancements = new AtomicInteger();
        ReveilMoteur reveil = new ReveilMoteur(() -> {
            avancements.incrementAndGet();
            return ReveilMoteur.Resultat.AVANCE;
        }, 200);
        reveil.demarrer();
        try {
            for (int i = 0; i < 1000; i++) {
                reveil.demander();
            }
            Thread.sleep(600);
            assertThat(avancements.get()).as("1000 signaux regroupés").isBetween(1, 2);
        } finally {
            reveil.arreter();
        }
    }

    @Test
    void unMoteurOccupeFaitRejouerLeSignal() throws Exception {
        AtomicInteger essais = new AtomicInteger();
        ReveilMoteur occupe = new ReveilMoteur(() -> essais.incrementAndGet() < 3 ? ReveilMoteur.Resultat.OCCUPE : ReveilMoteur.Resultat.AVANCE, 0);
        occupe.demarrer();
        try {
            occupe.demander();
            long fin = System.currentTimeMillis() + 2000;
            while (essais.get() < 3 && System.currentTimeMillis() < fin) { Thread.sleep(5); }
            assertThat(essais.get()).as("rejoué tant qu'un tick tourne, puis s'arrête").isEqualTo(3);
            Thread.sleep(200);
            assertThat(essais.get()).isEqualTo(3);
        } finally {
            occupe.arreter();
        }
    }

    @Test
    void uneErreurDAvancementNeTuePasLeFil() throws Exception {
        AtomicInteger appels = new AtomicInteger();
        ReveilMoteur fragile = new ReveilMoteur(() -> {
            if (appels.incrementAndGet() == 1) { throw new IllegalStateException("panne"); }
            return ReveilMoteur.Resultat.AVANCE;
        }, 0);
        fragile.demarrer();
        try {
            fragile.demander();
            Thread.sleep(100);
            fragile.demander();
            long fin = System.currentTimeMillis() + 2000;
            while (appels.get() < 2 && System.currentTimeMillis() < fin) { Thread.sleep(5); }
            assertThat(appels.get()).isEqualTo(2);
        } finally {
            fragile.arreter();
        }
    }

    private Run runRunning() {
        Run r = runPending();
        assertThat(runState.markRunning(r)).isTrue();
        return runRepository.findById(r.getId()).orElseThrow();
    }

    private Run runPending() {
        String code = "REVEIL-" + SEQUENCE.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job.setRetryCount(0);
        job = jobRepository.save(job);
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName("E");
        step = chainStepRepository.save(step);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setChainStep(step);
        run.setStatus(RunStatus.PENDING);
        run.setAttempt(0);
        return runRepository.save(run);
    }
}
