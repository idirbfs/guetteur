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
import com.homelab.app.scheduler.MetriquesParallelisme;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Métriques de parallélisme : runs non terminés par type et statut, toutes combinaisons publiées (zéros compris). */
@SpringBootTest
class MetriquesParallelismeTest {

    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ProductionRepository productionRepository;

    private double valeur(MeterRegistry registry, String type, String statut) {
        return registry.get("scheduler_runs_en_cours").tag("type", type).tag("statut", statut).gauge().value();
    }

    @Test
    void lesRunsActifsSontComptesParTypeEtStatutAvecLesZeros() {
        MeterRegistry registry = new SimpleMeterRegistry();
        MetriquesParallelisme metriques = new MetriquesParallelisme(registry, runRepository, productionRepository);
        metriques.rafraichir();
        double runningAvant = valeur(registry, "SHELL", "RUNNING");
        double waitingAvant = valeur(registry, "SHELL", "WAITING");

        Production prod = production(3, 2);
        metriques.rafraichir();

        assertThat(valeur(registry, "SHELL", "RUNNING")).isEqualTo(runningAvant + 3);
        assertThat(valeur(registry, "SHELL", "WAITING")).isEqualTo(waitingAvant + 2);
        // toutes les combinaisons existent, même sans run : la courbe redescend à 0 au lieu de s'interrompre
        assertThat(valeur(registry, "K8S_JOB", "HELD")).isGreaterThanOrEqualTo(0);
        assertThat(registry.get("scheduler_productions_en_cours").tag("statut", "RUNNING").gauge().value()).isGreaterThanOrEqualTo(1);

        // les runs terminés ne comptent plus
        runRepository.findByProductionId(prod.getId()).forEach(r -> {
            r.setStatus(RunStatus.DONE_OK);
            runRepository.save(r);
        });
        metriques.rafraichir();
        assertThat(valeur(registry, "SHELL", "RUNNING")).isEqualTo(runningAvant);
        assertThat(valeur(registry, "SHELL", "WAITING")).isEqualTo(waitingAvant);
    }

    private Production production(int enCours, int enAttente) {
        String code = "METRIQ-" + System.nanoTime();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        for (int i = 0; i < enCours + enAttente; i++) {
            Job job = new Job();
            job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
            job.setName("job-" + code + "-" + i);
            job.setType(JobType.SHELL);
            job.setTaskPayload("true");
            job = jobRepository.save(job);
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(job);
            s.setName("E" + i);
            s = chainStepRepository.save(s);
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(job);
            r.setChainStep(s);
            r.setStatus(i < enCours ? RunStatus.RUNNING : RunStatus.WAITING);
            r.setAttempt(0);
            runRepository.save(r);
        }
        return prod;
    }
}
