package com.homelab.app;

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
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Jointure de DAG : une étape à plusieurs prérequis évalue toutes ses dépendances. */
@SpringBootTest
class DagJoinTest {

    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void jointureAttendTousLesPrerequis() {
        Run c = jointure("JOIN-ATTEND", RunStatus.DONE_OK, RunStatus.RUNNING,
                DependencyCondition.ON_SUCCESS, DependencyCondition.ON_SUCCESS);
        runScheduler.advance();
        assertThat(statut(c)).as("B n'est pas terminé : C doit attendre").isEqualTo(RunStatus.WAITING);
    }

    @Test
    void jointureSauteSiUnPrerequisEchoue() {
        Run c = jointure("JOIN-SAUTE", RunStatus.DONE_OK, RunStatus.DONE_KO,
                DependencyCondition.ON_SUCCESS, DependencyCondition.ON_SUCCESS);
        runScheduler.advance();
        assertThat(statut(c)).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void jointureAlwaysTermineAvecEchec() {
        Run c = jointure("JOIN-ALWAYS", RunStatus.DONE_KO, RunStatus.DONE_OK,
                DependencyCondition.ALWAYS, DependencyCondition.ON_SUCCESS);
        runScheduler.advance();
        // satisfaite : C est promu et, démarré par lot, lancé dans la même passe
        assertThat(statut(c)).as("ALWAYS est satisfaite et B est OK")
                .isIn(RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_OK);
    }

    private RunStatus statut(Run run) {
        return runRepository.findById(run.getId()).orElseThrow().getStatus();
    }

    /** Construit A, B -> C ; renvoie le run de C (WAITING). */
    private Run jointure(String code, RunStatus statutA, RunStatus statutB,
                         DependencyCondition condA, DependencyCondition condB) {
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
        job = jobRepository.save(job);

        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        ChainStep c = etape(chain, job, "C");
        dependance(c, a, condA);
        dependance(c, b, condB);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);

        run(prod, job, a, statutA);
        run(prod, job, b, statutB);
        return run(prod, job, c, RunStatus.WAITING);
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        return chainStepRepository.save(s);
    }

    private void dependance(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(condition);
        dependencyRepository.save(d);
    }

    private Run run(Production prod, Job job, ChainStep step, RunStatus statut) {
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(job);
        r.setChainStep(step);
        r.setStatus(statut);
        r.setAttempt(0);
        return runRepository.save(r);
    }
}
