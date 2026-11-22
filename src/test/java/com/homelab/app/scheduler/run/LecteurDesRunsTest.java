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
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Lecture allégée des runs d'une passe (#148) : 4 requêtes quel que soit le nombre de runs, associations utilisables détachées. */
@SpringBootTest
class LecteurDesRunsTest {

    @Autowired LecteurDesRuns lecteur;
    @Autowired EntityManagerFactory emf;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    @Test
    void quatreRequetesEtAssociationsChargees() {
        Environment env = new Environment();
        env.setCode("LECT-" + System.nanoTime());
        env = environmentRepository.save(env);
        List<Long> productions = new ArrayList<>();
        for (int c = 0; c < 2; c++) {
            Chain chain = new Chain();
            chain.setEnvironment(env);
            chain.setName("lecture-" + c + "-" + env.getCode());
            chain = chainRepository.save(chain);
            Production p = new Production();
            p.setChain(chain);
            p.setDateProduction(LocalDate.now());
            p.setStatus(ProductionStatus.RUNNING);
            p = productionRepository.save(p);
            productions.add(p.getId());
            for (int i = 0; i < 5; i++) {
                Job j = new Job();
                j.setChainId(chain.getId());
                j.setName("j" + i);
                j.setType(JobType.SHELL);
                j.setTaskPayload("echo " + i);
                j = jobRepository.save(j);
                ChainStep s = new ChainStep();
                s.setChain(chain);
                s.setJob(j);
                s.setName("e" + i);
                s = stepRepository.save(s);
                Run r = new Run();
                r.setProduction(p);
                r.setJob(j);
                r.setChainStep(s);
                r.setStatus(RunStatus.WAITING);
                r.setAttempt(0);
                r.setScheduledAt(Instant.now());
                runRepository.save(r);
            }
        }

        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        boolean avant = stats.isStatisticsEnabled();
        stats.setStatisticsEnabled(true);
        stats.clear();
        List<Run> runs;
        try {
            runs = lecteur.lire(productions);
            assertThat(stats.getPrepareStatementCount()).as("productions, jobs, étapes, runs : aucune relecture par run")
                    .isEqualTo(4);
        } finally {
            stats.setStatisticsEnabled(avant);
        }
        assertThat(runs).hasSize(10);
        assertThat(runs).isSortedAccordingTo(java.util.Comparator.comparing(Run::getId));
        for (Run r : runs) {
            assertThat(r.getJob().getName()).startsWith("j");
            assertThat(r.getChainStep().getName()).startsWith("e");
            assertThat(r.getChainStep().getJob().getId()).isEqualTo(r.getJob().getId());
            assertThat(r.getProduction().getChain().getEnvironment().getCode()).isEqualTo(env.getCode());
        }
    }
}
