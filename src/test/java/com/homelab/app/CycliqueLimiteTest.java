package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.limites.LimitesProductions;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Limite de productions simultanées appliquée par le déclencheur CYCLIC (limite effective = min(valeur choisie, plafond)). */
@SpringBootTest
class CycliqueLimiteTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Autowired TriggerScheduler triggerScheduler;
    @Autowired LimitesProductions limites;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired MeterRegistry registry;

    private JobTrigger declencheur;

    @AfterEach
    void nettoyer() {
        limites.fixerGlobal(1);
        if (declencheur != null) {
            declencheur.setEnabled(false);
            triggerRepository.save(declencheur);
        }
    }

    private Chain chaine(int choisie, Instant t0) {
        Environment app = new Environment();
        app.setCode("LIM-" + N.incrementAndGet());
        app = environmentRepository.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload("sleep 3");
        job = jobRepository.save(job);
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName("limite-" + N.incrementAndGet());
        c.setMaxProductionsSimultanees(choisie);
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        stepRepository.save(s);
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(ScheduleType.CYCLIC);
        t.setCycleSeconds(60);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        t.setLastFiredAt(t0);
        declencheur = triggerRepository.save(t);
        return c;
    }

    private static Instant debut(int jour) {
        return LocalDateTime.of(2042, 3, 1, 10, 0).plusDays(jour * 3L).atZone(PARIS).toInstant();
    }

    private int nombre(Chain c) {
        return productionRepository.findByChainIdOrderByDateProductionDesc(c.getId()).size();
    }

    private double sautes(Chain c) {
        var compteur = registry.find("scheduler_cycles_sautes_total").tag("chaine", c.getName()).counter();
        return compteur == null ? 0 : compteur.count();
    }

    @Test
    void limiteParDefautUneSeuleProduction() {
        Instant t0 = debut(0);
        Chain c = chaine(1, t0);
        triggerScheduler.computeProductions(t0.plusSeconds(60));
        triggerScheduler.computeProductions(t0.plusSeconds(120));
        assertThat(nombre(c)).isEqualTo(1);
        assertThat(sautes(c)).isEqualTo(1);
    }

    @Test
    void limiteTroisQuatriemeIgnoreeEtComptee() {
        Instant t0 = debut(1);
        limites.fixerGlobal(5);
        Chain c = chaine(3, t0);
        for (int i = 1; i <= 4; i++) {
            triggerScheduler.computeProductions(t0.plusSeconds(60L * i));
        }
        List<Production> ps = productionRepository.findByChainIdOrderByDateProductionDesc(c.getId());
        assertThat(ps).extracting(Production::getOccurrence).containsExactlyInAnyOrder(0, 1, 2);
        assertThat(sautes(c)).isEqualTo(1);
    }

    @Test
    void creneauAVenirNonCompte() {
        Instant t0 = debut(2);
        Chain c = chaine(1, t0);
        triggerScheduler.computeProductions(t0.plusSeconds(60));
        double avant = sautes(c);
        // anticipation : le créneau de t0+120 est à venir pour « maintenant » = t0+119
        triggerScheduler.computeProductions(t0.plusSeconds(119));
        assertThat(nombre(c)).isEqualTo(1);
        assertThat(sautes(c)).isEqualTo(avant);
    }

    @Test
    void plafondGlobalLimiteLaValeurChoisie() {
        Instant t0 = debut(3);
        Chain c = chaine(3, t0); // plafond global 1 : une seule
        triggerScheduler.computeProductions(t0.plusSeconds(60));
        triggerScheduler.computeProductions(t0.plusSeconds(120));
        triggerScheduler.computeProductions(t0.plusSeconds(180));
        assertThat(nombre(c)).isEqualTo(1);
        assertThat(sautes(c)).isEqualTo(2);
    }

    @Test
    void plafondReleveAChaudS_appliqueAuCreneauSuivant() {
        Instant t0 = debut(4);
        Chain c = chaine(3, t0);
        triggerScheduler.computeProductions(t0.plusSeconds(60));
        triggerScheduler.computeProductions(t0.plusSeconds(120)); // ignoré (plafond 1)
        assertThat(nombre(c)).isEqualTo(1);
        limites.fixerApplication(c.getId(), 3);
        triggerScheduler.computeProductions(t0.plusSeconds(180));
        assertThat(nombre(c)).isEqualTo(2);
    }
}
