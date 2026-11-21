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
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.SimuleExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fin des jobs SIMULE par minuteur (#147) : un run en mode poll se conclut à {@code début + durée} comme un vrai job
 * (transaction propre, réveil du moteur), sans attendre une passe d'avancement ; le poll reste le filet (redémarrage).
 * Avant, sa fin n'était constatée qu'au passage suivant du moteur : le retard mesuré au test de charge en était gonflé.
 */
@SpringBootTest
class SimuleMinuteurTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired RunStateService runState;
    @Autowired VariableService variableService;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ProductionRepository productionRepository;

    private SimuleExecutor executeur() {
        SchedulerProperties props = new SchedulerProperties();
        return new SimuleExecutor(runState, variableService, props, new ClockService(Clock.systemUTC(), props));
    }

    @Test
    void leRunSeTermineASonEcheanceSansPasseNiPoll() {
        SimuleExecutor executeur = executeur();
        Run r = run("{\"dureeMs\":300}", null);
        executeur.dispatch(r);
        assertThat(statut(r)).isEqualTo(RunStatus.RUNNING);

        attendre(() -> statut(r) == RunStatus.DONE_OK, 5_000);
        assertThat(relire(r).getDetails()).contains("Succès simulé");
    }

    @Test
    void unEchecTireAuSortPasseParLeCheminDesEchecs() {
        SimuleExecutor executeur = executeur();
        Run r = run("{\"dureeMs\":100,\"tauxEchec\":1}", null);
        executeur.dispatch(r);
        attendre(() -> statut(r) == RunStatus.DONE_KO, 5_000);
        assertThat(relire(r).getExitCode()).isEqualTo(1);
    }

    @Test
    void leDelaiDuJobSAppliqueAuMinuteur() {
        SimuleExecutor executeur = executeur();
        Run r = run("{\"dureeMs\":600000}", 1);
        executeur.dispatch(r);
        attendre(() -> statut(r) == RunStatus.DONE_KO, 5_000);
        assertThat(relire(r).getExitCode()).isEqualTo(124);
    }

    @Test
    void lArretAnnuleLeMinuteur() throws Exception {
        SimuleExecutor executeur = executeur();
        Run r = run("{\"dureeMs\":800}", null);
        executeur.dispatch(r);
        assertThat(executeur.abort(r)).as("minuteur annulé").isTrue();
        Thread.sleep(1_500);
        assertThat(statut(r)).as("rien n'est conclu après l'arrêt").isEqualTo(RunStatus.RUNNING);
    }

    // ---- fabrique ----

    private Run run(String payload, Integer timeoutSecondes) {
        Environment env = new Environment();
        env.setCode("SMN" + SEQ.incrementAndGet() + "-" + System.nanoTime());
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
        prod = productionRepository.save(prod);
        Job j = new Job();
        j.setChainId(chain.getId());
        j.setName("smn-" + SEQ.incrementAndGet());
        j.setType(JobType.SIMULE);
        j.setTaskPayload(payload);
        if (timeoutSecondes != null) {
            j.setTimeoutSeconds(timeoutSecondes);
        }
        j = jobRepository.save(j);
        ChainStep st = new ChainStep();
        st.setChain(chain);
        st.setJob(j);
        st.setName("etape");
        st = chainStepRepository.save(st);
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(j);
        r.setChainStep(st);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        return runRepository.save(r);
    }

    private Run relire(Run r) {
        return runRepository.findById(r.getId()).orElseThrow();
    }

    private RunStatus statut(Run r) {
        return relire(r).getStatus();
    }

    private static void attendre(BooleanSupplier condition, long maxMs) {
        long fin = System.currentTimeMillis() + maxMs;
        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("condition attendue en " + maxMs + " ms").isLessThan(fin);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
