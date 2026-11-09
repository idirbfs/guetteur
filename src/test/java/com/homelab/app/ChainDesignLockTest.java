package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ChainDesignService;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepDesign;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Sérialisation sur la ligne de la chaîne : une création ou une relance de production attend la fin d'une
 * publication en cours (verrou de ligne pris par le CAS de version), puis voit les étapes publiées.
 * Sans ce verrou, la production serait construite sur les anciennes étapes puis jouée avec les nouveaux liens.
 */
@SpringBootTest
@Import(ChainDesignLockTest.Scenario.class)
class ChainDesignLockTest {

    @Autowired Scenario scenario;

    @Test
    void creationDeProductionAttendLaPublicationEtVoitLesNouvellesEtapes() throws Exception {
        scenario.creationAttendLaPublication("DL-CREATION");
    }

    @Test
    void relanceDeProductionAttendLaPublicationEtVoitLesNouvellesEtapes() throws Exception {
        scenario.relanceAttendLaPublication("DL-RELANCE");
    }

    /** Scénarios partagés avec {@link ChainDesignPostgresTest} (bean importé par chaque classe de test). */
    static class Scenario {

        /** Durée pendant laquelle la publication garde le verrou après avoir écrit. */
        private static final long TENUE_MS = 600;

        @Autowired ApplicationRepository applicationRepository;
        @Autowired ChainRepository chainRepository;
        @Autowired JobRepository jobRepository;
        @Autowired ChainStepRepository stepRepository;
        @Autowired JobTriggerRepository triggerRepository;
        @Autowired ProductionRepository productionRepository;
        @Autowired RunRepository runRepository;
        @Autowired ChainDesignService designService;
        @Autowired TriggerScheduler triggerScheduler;
        @Autowired OperatorService operatorService;
        @Autowired TransactionTemplate transactions;

        void creationAttendLaPublication(String code) throws Exception {
            Chain chain = chaineAvecUneEtape(code, "ANCIENNE");
            JobTrigger trigger = declencheur(chain);

            Long productionId = pendantUnePublication(chain, "NOUVELLE",
                    () -> triggerScheduler.fireNow(trigger, Instant.now()).getId());

            assertThat(nomsDesEtapesDesRuns(productionId)).containsExactly("NOUVELLE");
        }

        void relanceAttendLaPublication(String code) throws Exception {
            Chain chain = chaineAvecUneEtape(code, "ANCIENNE");
            ChainStep ancienne = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId()).get(0);
            Production prod = new Production();
            prod.setChain(chain);
            prod.setDateProduction(LocalDate.now().minusDays(1));
            prod.setStatus(ProductionStatus.DONE_KO);
            Production terminee = productionRepository.save(prod);
            Run run = new Run();
            run.setProduction(terminee);
            run.setChainStep(ancienne);
            run.setJob(ancienne.getJob());
            run.setStatus(RunStatus.DONE_KO);
            run.setAttempt(1);
            runRepository.save(run);

            pendantUnePublication(chain, "NOUVELLE",
                    () -> operatorService.rerunProduction(terminee.getId(), "test").getId());

            // l'ancienne étape (retirée, elle avait un run) garde son run ; la nouvelle en reçoit un
            assertThat(nomsDesEtapesDesRuns(terminee.getId())).containsExactlyInAnyOrder("ANCIENNE", "NOUVELLE");
        }

        /**
         * Publie (remplace toutes les étapes par {@code nouvelle}) dans une transaction qui garde le verrou
         * {@link #TENUE_MS} ms après avoir écrit ; pendant ce temps {@code action} est lancée sur un autre
         * thread : elle doit attendre le commit de la publication.
         */
        private <T> T pendantUnePublication(Chain chain, String nouvelle, Supplier<T> action) throws Exception {
            Job job = jobRepository.findByApplicationIdOrderByName(chain.getApplication().getId()).get(0);
            DesignRequest req = new DesignRequest(0L, null,
                    List.of(new StepDesign("n", null, nouvelle, new JobDesign(job.getId(), null, null, null))),
                    List.of());
            CountDownLatch publiee = new CountDownLatch(1);
            CountDownLatch liberer = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> publication = pool.submit(() -> transactions.executeWithoutResult(t -> {
                    designService.publish(chain.getId(), req, "test");
                    publiee.countDown();
                    try {
                        liberer.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
                assertThat(publiee.await(10, TimeUnit.SECONDS)).as("publication écrite, verrou tenu").isTrue();

                Future<T> concurrente = pool.submit(action::get);
                assertThatThrownBy(() -> concurrente.get(TENUE_MS, TimeUnit.MILLISECONDS))
                        .as("l'action doit attendre le verrou de la chaîne")
                        .isInstanceOf(TimeoutException.class);

                liberer.countDown();
                publication.get(10, TimeUnit.SECONDS);
                return concurrente.get(10, TimeUnit.SECONDS);
            } finally {
                liberer.countDown();
                pool.shutdownNow();
            }
        }

        private List<String> nomsDesEtapesDesRuns(Long productionId) {
            return runRepository.findByProductionId(productionId).stream()
                    .map(r -> r.getChainStep().getName()).toList();
        }

        private Chain chaineAvecUneEtape(String code, String nomEtape) {
            Application app = new Application();
            app.setCode(code);
            app.setName(code);
            app = applicationRepository.save(app);
            Job job = new Job();
            job.setApplication(app);
            job.setName("j");
            job.setType(JobType.SHELL);
            job.setTaskPayload("echo ok");
            job = jobRepository.save(job);
            Chain chain = new Chain();
            chain.setApplication(app);
            chain.setName(code);
            chain = chainRepository.save(chain);
            ChainStep step = new ChainStep();
            step.setChain(chain);
            step.setJob(job);
            step.setName(nomEtape);
            stepRepository.save(step);
            return chain;
        }

        private JobTrigger declencheur(Chain chain) {
            JobTrigger trigger = new JobTrigger();
            trigger.setTargetType(TargetType.CHAIN);
            trigger.setTargetId(chain.getId());
            trigger.setScheduleType(ScheduleType.MANUAL);
            return triggerRepository.save(trigger);
        }
    }
}
