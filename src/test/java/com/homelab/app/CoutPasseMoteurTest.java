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
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Coût d'une passe d'avancement : le nombre de requêtes SQL ne doit pas croître avec (étapes en attente × dépendances de la
 * chaîne). Sur une chaîne de 200 étapes et 112 dépendances, la passe relisait toutes les dépendances de la chaîne (avec leurs
 * entités liées) pour chaque étape WAITING, soit des dizaines de milliers de requêtes et une passe de ~30 s : les
 * attentes mesurées entre états venaient de là.
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class CoutPasseMoteurTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired EntityManagerFactory entityManagerFactory;

    @Test
    void lePasseNeRelitPasLesDependancesPourChaqueEtapeEnAttente() {
        int racines = 40;
        int dependants = 40;
        Production prod = chaine(racines, dependants);
        // la base de test est partagée : les productions actives laissées par d'autres tests feraient aussi leur passe
        productionRepository.findByStatusIn(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING)).stream()
                .filter(p -> !p.getId().equals(prod.getId()))
                .forEach(p -> {
                    p.setStatus(ProductionStatus.ABORTED);
                    productionRepository.save(p);
                });
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        runScheduler.advance();

        long requetes = stats.getPrepareStatementCount();
        // chaque dépendant (2 prérequis) devient PENDING
        assertThat(runRepository.findByProductionId(prod.getId()).stream().filter(r -> r.getStatus() == RunStatus.PENDING).count())
                .isEqualTo(dependants);
        // une poignée de requêtes (46 mesurées), indépendante de racines x dépendants ; l'ancien code en émettait 3 606
        assertThat(requetes).as("requêtes d'une passe sur 80 étapes").isLessThan(200L);
    }

    /** `racines` étapes DONE_OK, puis `dependants` étapes WAITING qui dépendent chacune de deux racines. */
    private Production chaine(int racines, int dependants) {
        String code = "COUT-" + SEQUENCE.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < racines + dependants; i++) {
            Job job = new Job();
            job.setApplication(app);
            job.setName("job-" + code + "-" + i);
            job.setType(JobType.SHELL);
            job.setTaskPayload("true");
            jobs.add(jobRepository.save(job));
        }
        List<ChainStep> etapes = new ArrayList<>();
        for (int i = 0; i < racines + dependants; i++) {
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(jobs.get(i));
            s.setName("E" + i);
            etapes.add(chainStepRepository.save(s));
        }
        for (int d = 0; d < dependants; d++) {
            for (int k = 0; k < 2; k++) {
                ChainDependency dep = new ChainDependency();
                dep.setStep(etapes.get(racines + d));
                dep.setDependsOnStep(etapes.get((d + k) % racines));
                dep.setCondition(DependencyCondition.ON_SUCCESS);
                dependencyRepository.save(dep);
            }
        }
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        for (int i = 0; i < racines + dependants; i++) {
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(jobs.get(i));
            r.setChainStep(etapes.get(i));
            r.setStatus(i < racines ? RunStatus.DONE_OK : RunStatus.WAITING);
            r.setAttempt(0);
            runRepository.save(r);
        }
        return prod;
    }
}
