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
import com.homelab.app.scheduler.run.executors.FileWatchExecutor;
import com.homelab.app.scheduler.run.executors.SftpExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Drapeaux coupés (défaut en production) : pas d'exécuteur, le run échoue proprement au lieu de rester bloqué. */
@SpringBootTest(properties = {"scheduler.sftp.enabled=false", "scheduler.filewatch.enabled=false"})
class SftpFileWatchDesactivesTest {

    @Autowired ApplicationContext contexte;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired RunScheduler runScheduler;

    @Test
    void aucunExecuteurSansLeDrapeau() {
        assertThat(contexte.getBeanNamesForType(SftpExecutor.class)).isEmpty();
        assertThat(contexte.getBeanNamesForType(FileWatchExecutor.class)).isEmpty();
    }

    @Test
    void unRunDeCesTypesEchoueAvecUnMessageClair() {
        Application a = new Application();
        a.setCode("OFF" + System.nanoTime());
        a.setName("Off");
        a = applicationRepository.save(a);
        Chain c = new Chain();
        c.setApplication(a);
        c.setName("chaine-off");
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        p = productionRepository.save(p);
        Run sftp = run(a, p, JobType.SFTP, "{\"connexion\":\"x\",\"operation\":\"LIST\",\"remote\":\"/\"}");
        Run attente = run(a, p, JobType.FILE_WATCH, "{\"path\":\"x\"}");

        runScheduler.advance();

        for (Run r : new Run[]{sftp, attente}) {
            Run relu = runRepository.findById(r.getId()).orElseThrow();
            assertThat(relu.getStatus()).isEqualTo(RunStatus.DONE_KO);
            assertThat(relu.getDetails()).contains("Aucun exécuteur disponible pour le type "
                    + r.getJob().getType());
        }
    }

    private Run run(Application a, Production p, JobType type, String payload) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, a));
        job.setName("off-" + type + "-" + System.nanoTime());
        job.setType(type);
        job.setTaskPayload(payload);
        job = jobRepository.save(job);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        return runRepository.save(r);
    }
}
