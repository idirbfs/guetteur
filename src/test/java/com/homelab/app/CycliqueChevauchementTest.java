package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.run.RunScheduler;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;


/** Option {@code scheduler.creneaux.chevauchement-cyclique=true} : une production à chaque créneau, même si la précédente tourne encore. */
@SpringBootTest(properties = "scheduler.creneaux.chevauchement-cyclique=true")
class CycliqueChevauchementTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Autowired TriggerScheduler triggerScheduler;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired MeterRegistry registry;

    @Test
    void unNouveauCreneauCreeUneOccurrenceMemeSiLaPrecedenteTourneEncore() {
        Environment app = new Environment();
        app.setCode("CHV-" + N.incrementAndGet());
        app = environmentRepository.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload("sleep 3");
        job = jobRepository.save(job);
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName("chevauche-" + N.incrementAndGet());
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        stepRepository.save(s);
        Instant t0 = LocalDateTime.of(2041, 3, 1, 10, 0).atZone(PARIS).toInstant();
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(ScheduleType.CYCLIC);
        t.setCycleSeconds(60);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        t.setLastFiredAt(t0);
        t = triggerRepository.save(t);

        triggerScheduler.computeProductions(t0.plusSeconds(60));  // occurrence 0, reste PENDING
        triggerScheduler.computeProductions(t0.plusSeconds(120)); // la précédente n'est pas finie : une occurrence 1 naît quand même
        triggerScheduler.computeProductions(t0.plusSeconds(180));

        List<Production> ps = productionRepository.findByChainIdOrderByDateProductionDesc(c.getId()).stream()
                .sorted(java.util.Comparator.comparingInt(Production::getOccurrence)).toList();
        assertThat(ps).extracting(Production::getOccurrence).containsExactly(0, 1, 2);
        var saute = registry.find("scheduler_cycles_sautes_total").tag("chaine", c.getName()).counter();
        assertThat(saute == null ? 0 : saute.count()).isZero();
        t.setEnabled(false);
        triggerRepository.save(t);
    }
}
