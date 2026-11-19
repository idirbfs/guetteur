package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Test de chaos #1 — le scheduler a redémarré en pleine exécution locale (SHELL). */
@SpringBootTest
class OrphanReconciliationTest {

    @Autowired RunScheduler runScheduler;
    @Autowired com.homelab.app.scheduler.run.RunStateService runState;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void runLocalOrphelinEstReconcilieKo() {
        // application + chaîne + production + run RUNNING avec startedAt il y a 2 h
        Application app = new Application();
        app.setCode("ORPHAN");
        app.setName("Orphan");
        app = applicationRepository.save(app);

        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-orphan");
        chain = chainRepository.save(chain);

        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("orphan-shell");
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo never");
        job = jobRepository.save(job);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now().minusDays(3));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        prod = productionRepository.save(prod);

        Run running = new Run();
        running.setProduction(prod);
        running.setJob(job);
        running.setStatus(RunStatus.RUNNING);
        running.setAttempt(1);
        running.setStartedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        running = runRepository.save(running);

        // le moteur tourne : réconciliation de l'orphelin
        runScheduler.reconcileOrphans();

        Run after = runRepository.findById(running.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(after.getExitCode()).isEqualTo(500);
        assertThat(after.getDetails()).contains("Réconcilié : l'orchestrateur a redémarré, l'exécution locale"
                + " est considérée perdue après 65 min");
    }

    @Test
    void jobLongNEstPasUnOrphelin() {
        Application app = new Application();
        app.setCode("ORPHAN-LONG");
        app.setName("Orphan long");
        app = applicationRepository.save(app);

        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-orphan-long");
        chain = chainRepository.save(chain);

        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("long-shell");
        job.setType(JobType.SHELL);
        job.setTaskPayload("sleep 9999");
        job.setTimeoutSeconds(10800); // 3 h : un run de 2 h est légitime
        job = jobRepository.save(job);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now().minusDays(4));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        prod = productionRepository.save(prod);

        Run running = new Run();
        running.setProduction(prod);
        running.setJob(job);
        running.setStatus(RunStatus.RUNNING);
        running.setAttempt(1);
        running.setStartedAt(Instant.now().minus(2, ChronoUnit.HOURS));
        running = runRepository.save(running);

        runScheduler.reconcileOrphans();

        Run after = runRepository.findById(running.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void nouvelleTentativeMesureeDepuisSonDebut() {
        // timeout 1800 s, 1 relance : seuil d'orphelin max(15, 30 + 5) = 35 min. La 1re tentative a
        // commencé il y a 40 min ; la 2e démarre maintenant et ne doit pas être déclarée orpheline.
        Application app = new Application();
        app.setCode("ORPHAN-RETRY");
        app.setName("Orphan retry");
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-orphan-retry");
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("retry-shell");
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job.setTimeoutSeconds(1800);
        job.setRetryCount(1);
        job.setRetryDelaySeconds(60);
        job = jobRepository.save(job);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now().minusDays(5));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now().minus(40, ChronoUnit.MINUTES));
        prod = productionRepository.save(prod);
        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setStatus(RunStatus.PENDING); // 1re tentative en échec, relance due
        run.setAttempt(1);
        Instant premiereTentative = Instant.now().minus(40, ChronoUnit.MINUTES);
        run.setStartedAt(premiereTentative);
        run = runRepository.save(run);

        assertThat(runState.markRunning(run)).isTrue();
        Run enCours = runRepository.findById(run.getId()).orElseThrow();
        assertThat(enCours.getAttempt()).isEqualTo(2);
        assertThat(enCours.getStartedAt()).as("début de la tentative en cours")
                .isAfter(Instant.now().minus(1, ChronoUnit.MINUTES));

        runScheduler.reconcileOrphans();

        assertThat(runRepository.findById(run.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.RUNNING);
    }
}
