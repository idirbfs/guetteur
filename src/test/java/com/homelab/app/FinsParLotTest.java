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
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fins de runs par lot (#147) : les succès conclus pendant une passe d'avancement (exécuteurs sondés par poll) sont
 * écrits ensemble, en une transaction par lot, au lieu d'un commit par run (68 % du temps d'un commit était l'attente du
 * journal au profil du 21/11/2026).
 */
@SpringBootTest
class FinsParLotTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired RunStateService runState;
    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void unLotConclutSesRunsEnUneTransactionEtIgnoreUnRunQuiNEstPlusRunning() {
        Production p = production();
        Run a = run(p, "{}", RunStatus.RUNNING);
        Run b = run(p, "{}", RunStatus.RUNNING);
        Run arrete = run(p, "{}", RunStatus.ABORTED);

        Set<Long> conclus = runState.terminerLot(List.of(
                new RunStateService.FinDeRun(a, 0, "ref-a", "fini a"),
                new RunStateService.FinDeRun(b, 0, null, "fini b"),
                new RunStateService.FinDeRun(arrete, 0, null, "trop tard")));

        assertThat(conclus).containsExactlyInAnyOrder(a.getId(), b.getId());
        Run la = relire(a), lb = relire(b);
        assertThat(la.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(la.getOutputRef()).isEqualTo("ref-a");
        assertThat(la.getDetails()).isEqualTo("fini a");
        assertThat(la.getExitCode()).isZero();
        assertThat(la.getEndedAt()).isNotNull();
        assertThat(lb.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(relire(arrete).getStatus()).as("un arrêt opérateur n'est jamais écrasé").isEqualTo(RunStatus.ABORTED);
        assertThat(relire(arrete).getDetails()).isNull();
    }

    @Test
    void lesSuccesConclusPendantUnePassePartentEnLotPuisLaProductionSeClot() {
        Production p = production();
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Run r = run(p, "{\"dureeMs\":0}", RunStatus.RUNNING);
            r.setStartedAt(Instant.now().minusSeconds(5));
            runs.add(runRepository.save(r));
        }
        long lotsAvant = runState.lotsDeFins();

        runScheduler.advance();

        assertThat(runs).allSatisfy(r -> assertThat(relire(r).getStatus()).isEqualTo(RunStatus.DONE_OK));
        assertThat(runState.lotsDeFins() - lotsAvant).as("les 5 fins de la passe en un lot").isEqualTo(1);

        for (int i = 0; i < 3 && statutProd(p) == ProductionStatus.RUNNING; i++) {
            runScheduler.advance();
        }
        assertThat(statutProd(p)).as("clôture à la passe suivante").isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void unEchecGardeLeCheminUnitaireEtSesRetries() {
        Production p = production();
        Run r = run(p, "{\"tauxEchec\":1}", RunStatus.RUNNING);
        r.setStartedAt(Instant.now().minusSeconds(5));
        r = runRepository.save(r);
        Job j = r.getJob();
        j.setRetryCount(1);
        j.setRetryDelaySeconds(0);
        jobRepository.save(j);

        runScheduler.advance();

        Run lu = relire(r);
        assertThat(lu.getStatus()).as("retry : repassé PENDING, pas conclu en lot").isEqualTo(RunStatus.PENDING);
        assertThat(lu.getExitCode()).isEqualTo(1);
    }

    // ---- fabrique ----

    private Production production() {
        Environment env = new Environment();
        env.setCode("FPL" + SEQ.incrementAndGet() + "-" + System.nanoTime());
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

    private Run run(Production p, String payload, RunStatus statut) {
        Job j = new Job();
        j.setChainId(p.getChain().getId());
        j.setName("fpl-" + SEQ.incrementAndGet());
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
        r.setStatus(statut);
        r.setAttempt(statut == RunStatus.RUNNING ? 1 : 0);
        r.setStartedAt(statut == RunStatus.RUNNING ? Instant.now() : null);
        return runRepository.save(r);
    }

    private Run relire(Run r) {
        return runRepository.findById(r.getId()).orElseThrow();
    }

    private ProductionStatus statutProd(Production p) {
        return productionRepository.findById(p.getId()).orElseThrow().getStatus();
    }
}
