package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.SimuleExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Jobs SIMULE en mode thread (#128) : places d'exécution (#92), lancement gardé (#93), abort, poll hors places. */
@SpringBootTest
class SimuleThreadTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired RunStateService runState;
    @Autowired VariableService variableService;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired SimuleExecutor executeurDuContexte;

    @Test
    void auDelaDesThreadsLesRunsRestentPendingPuisPartent() {
        SimuleExecutor executeur = executeur(2);
        Production p = production();
        Run r1 = run(p, "{\"dureeMs\":800,\"mode\":\"thread\"}");
        Run r2 = run(p, "{\"dureeMs\":800,\"mode\":\"thread\"}");
        Run r3 = run(p, "{\"dureeMs\":800,\"mode\":\"thread\"}");

        executeur.dispatch(r1);
        executeur.dispatch(r2);
        assertThat(executeur.placesLibres()).isZero();
        executeur.dispatch(r3);
        assertThat(statut(r3)).as("aucun thread libre : pas RUNNING sans thread").isEqualTo(RunStatus.PENDING);

        attendre(() -> statut(r1) == RunStatus.DONE_OK && statut(r2) == RunStatus.DONE_OK);
        attendre(() -> executeur.placesLibres() == 2);
        executeur.dispatch(runRepository.findById(r3.getId()).orElseThrow());
        attendre(() -> statut(r3) == RunStatus.DONE_OK);
        Run fini = runRepository.findById(r3.getId()).orElseThrow();
        assertThat(fini.getAttempt()).isEqualTo(1);
        assertThat(fini.getDetails()).contains("Succès simulé (durée 800 ms, tentative 1)");
    }

    @Test
    void lesRunsEnModePollNePrennentPasDePlace() {
        SimuleExecutor executeur = executeur(1);
        Production p = production();
        Run occupe = run(p, "{\"dureeMs\":800,\"mode\":\"thread\"}");
        Run poll = run(p, "{\"dureeMs\":60000}");

        executeur.dispatch(occupe);
        assertThat(executeur.placesLibres()).isZero();
        assertThat(executeur.occupeUnePlace(poll)).isFalse();
        executeur.dispatch(poll);
        assertThat(statut(poll)).isEqualTo(RunStatus.RUNNING);
        assertThat(executeur.poll(runRepository.findById(occupe.getId()).orElseThrow()))
                .as("un run en mode thread n'est jamais conclu par poll").isFalse();
        attendre(() -> statut(occupe) == RunStatus.DONE_OK);
    }

    @Test
    void lAbortInterromptLAttenteEtLibereLaPlace() {
        SimuleExecutor executeur = executeur(1);
        Production p = production();
        Run r = run(p, "{\"dureeMs\":60000,\"mode\":\"thread\"}");
        executeur.dispatch(r);
        attendre(() -> executeur.estEnCours(r.getId()));

        assertThat(executeur.abort(r)).isTrue();
        attendre(() -> executeur.placesLibres() == 1);
        assertThat(executeur.estEnCours(r.getId())).isFalse();
        assertThat(statut(r)).as("l'abort ne conclut rien : le statut est fixé par l'opérateur").isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void unEchecEnModeThreadEstConcluParLaTentativeLancee() {
        SimuleExecutor executeur = executeur(1);
        Production p = production();
        Run r = run(p, "{\"dureeMs\":10,\"tauxEchec\":1,\"mode\":\"thread\"}");
        executeur.dispatch(r);
        attendre(() -> statut(r) == RunStatus.DONE_KO);
        assertThat(runRepository.findById(r.getId()).orElseThrow().getExitCode()).isEqualTo(1);
    }

    @Test
    void leMoteurPoseLeMotifDAttenteQuandLesThreadsSontPris() {
        int threads = executeurDuContexte.placesLibres();
        assertThat(threads).isPositive().isLessThan(100);
        Production p = production();
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < threads + 3; i++) {
            runs.add(run(p, "{\"dureeMs\":1500,\"mode\":\"thread\"}"));
        }

        runScheduler.advance();

        long enAttente = runs.stream().map(this::relire)
                .filter(r -> r.getStatus() == RunStatus.PENDING)
                .peek(r -> assertThat(r.getMotifAttente()).contains("en attente d'un thread d'exécution SIMULE"))
                .count();
        assertThat(enAttente).isGreaterThanOrEqualTo(3);
        for (int i = 0; i < 20 && runs.stream().anyMatch(r -> !estTermine(statut(r))); i++) {
            attendre(() -> executeurDuContexte.placesLibres() > 0);
            runScheduler.advance();
        }
        attendre(() -> runs.stream().allMatch(r -> statut(r) == RunStatus.DONE_OK));
        attendre(() -> executeurDuContexte.placesLibres() == threads);
    }

    // ---- fabrique ----

    private SimuleExecutor executeur(int threads) {
        SchedulerProperties props = new SchedulerProperties();
        props.setWorkerThreads(threads);
        return new SimuleExecutor(runState, variableService, props, new ClockService(Clock.systemUTC(), props));
    }

    private Production production() {
        Environment env = new Environment();
        env.setCode("SIMT" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + env.getCode());
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        return productionRepository.save(prod);
    }

    private Run run(Production p, String payload) {
        Job j = new Job();
        j.setChainId(p.getChain().getId());
        j.setName("simt-" + SEQ.incrementAndGet());
        j.setType(JobType.SIMULE);
        j.setTaskPayload(payload);
        j = jobRepository.save(j);
        ChainStep st = new ChainStep();
        st.setChain(p.getChain());
        st.setJob(j);
        st.setName("etape-" + j.getName());
        st = chainStepRepository.save(st);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(j);
        r.setChainStep(st);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        return runRepository.save(r);
    }

    private Run relire(Run run) {
        return runRepository.findById(run.getId()).orElseThrow();
    }

    private RunStatus statut(Run run) {
        return relire(run).getStatus();
    }

    private static boolean estTermine(RunStatus s) {
        return s == RunStatus.DONE_OK || s == RunStatus.DONE_KO || s == RunStatus.SKIPPED || s == RunStatus.ABORTED;
    }

    private static void attendre(BooleanSupplier condition) {
        long fin = System.currentTimeMillis() + 15_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > fin) {
                throw new AssertionError("condition non atteinte en 15 s");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
}
