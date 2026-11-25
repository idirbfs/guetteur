package com.homelab.app.scheduler.run;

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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fins de runs des fils d'exécution écrites par lot (#159) : plusieurs fins déposées partent en une transaction, et le
 * résultat d'une tentative périmée ne conclut jamais la tentative suivante.
 */
@SpringBootTest
@TestPropertySource(properties = {"scheduler.fins-regroupement-ms=50", "scheduler.fins-threads=1"}) // un seul fil : le test compte les lots
class FinsParLotTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired FileDeFins file;
    @Autowired RunStateService runState;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    @Test
    void plusieursFinsPartentEnUnLot() throws InterruptedException {
        List<Run> runs = runsEnCours(5, 0);
        long lotsAvant = runState.lotsDeFins();

        for (Run r : runs) {
            assertThat(file.deposer(new RunStateService.FinDeRun(r, 0, null, "ok", 0))).isTrue();
        }
        file.attendreVide(2000);

        for (Run r : runs) {
            Run lu = runRepository.findById(r.getId()).orElseThrow();
            assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_OK);
            assertThat(lu.getDetails()).isEqualTo("ok");
        }
        assertThat(runState.lotsDeFins() - lotsAvant).as("un seul lot pour cinq fins").isEqualTo(1);
    }

    @Test
    void uneTentativePerimeeNeConclutPasLaSuivante() throws InterruptedException {
        Run r = runsEnCours(1, 2).get(0); // tentative courante : 2

        file.deposer(new RunStateService.FinDeRun(r, 0, null, "ancienne tentative", 1));
        file.attendreVide(2000);

        Run lu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu.getDetails()).isNull();
    }

    private List<Run> runsEnCours(int n, int tentative) {
        String code = "FINS" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Environment env = new Environment();
        env.setCode(code);
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Job j = new Job();
            j.setChainId(chain.getId());
            j.setName("sim-" + i);
            j.setType(JobType.SIMULE);
            j.setTaskPayload("{}");
            j = jobRepository.save(j);
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(j);
            s.setName("E" + i);
            s = chainStepRepository.save(s);
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(j);
            r.setChainStep(s);
            r.setStatus(RunStatus.RUNNING);
            r.setAttempt(tentative);
            r.setStartedAt(Instant.now());
            r.setScheduledAt(Instant.now());
            runs.add(runRepository.save(r));
        }
        return runs;
    }
}
