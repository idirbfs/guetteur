package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.OperatorService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sur un vrai PostgreSQL, une action opérateur ne doit pas se bloquer elle-même : OperatorService
 * modifie un run dans sa transaction puis appelle advance(), dont les CAS (REQUIRES_NEW) visent la
 * même ligne. Tant que la transaction englobante n'est pas commitée, ces CAS attendent son verrou.
 * H2 ne le montre pas (timeout de verrou silencieux) ; Postgres, si.
 */
class OperatorLockingTest extends AbstractPostgresTest {

    @Autowired OperatorService operatorService;
    @Autowired Engine engine;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void liberer_unRunHeld_leFaitAvancerImmediatement() {
        Run held = runHeld("LOCK-RELEASE");

        operatorService.releaseRun(held.getId(), "test");

        RunStatus apres = runRepository.findById(held.getId()).orElseThrow().getStatus();
        assertThat(apres)
                .as("après la libération, advance() doit avoir fait avancer le run (pas resté WAITING)")
                .isNotEqualTo(RunStatus.WAITING)
                .isNotEqualTo(RunStatus.HELD);
    }

    @Test
    void relancerUneProduction_laFaitAvancerSansSeBloquer() {
        Run termine = runHeld("LOCK-RERUN");
        // le run est déjà terminé : la production doit repartir de zéro
        terminer(termine);

        long debut = System.nanoTime();
        operatorService.rerunProduction(termine.getProduction().getId(), "test");
        long secondes = (System.nanoTime() - debut) / 1_000_000_000L;

        RunStatus apres = runRepository.findById(termine.getId()).orElseThrow().getStatus();
        assertThat(secondes).as("la relance ne doit pas attendre un verrou (lock_timeout = 5 s)").isLessThan(4);
        assertThat(apres)
                .as("après la relance, advance() doit avoir fait avancer le run (pas resté WAITING)")
                .isNotEqualTo(RunStatus.WAITING);
    }

    @Test
    void lancementManuel_faitAvancerLesRunsAvantLeTickSuivant() {
        Run modele = runHeld("LOCK-FIRE");
        Chain chain = modele.getProduction().getChain();
        ChainStep etape = new ChainStep();
        etape.setChain(chain);
        etape.setJob(modele.getJob());
        etape.setName("etape-fire");
        etape.setOrderHint(1);
        stepRepository.save(etape);
        JobTrigger trigger = new JobTrigger();
        trigger.setTargetType(TargetType.CHAIN);
        trigger.setTargetId(chain.getId());
        trigger.setScheduleType(ScheduleType.MANUAL);
        trigger.setProductionDateOffset(1); // date distincte de la production du modèle
        trigger = triggerRepository.save(trigger);

        Production production = engine.fire(trigger.getId());

        assertThat(runRepository.findByProductionId(production.getId()))
                .as("le lancement manuel doit faire avancer ses runs sans attendre le tick suivant (30 s)")
                .isNotEmpty()
                .allSatisfy(r -> assertThat(r.getStatus()).isNotEqualTo(RunStatus.WAITING));
    }

    private void terminer(Run run) {
        Run r = runRepository.findById(run.getId()).orElseThrow();
        r.setStatus(RunStatus.DONE_OK);
        r.setEndedAt(Instant.now());
        runRepository.save(r);
    }

    private Run runHeld(String code) {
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
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);

        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setStatus(RunStatus.HELD);
        run.setAttempt(0);
        return runRepository.save(run);
    }
}
