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

/** Exécution cyclique réelle : une occurrence de production par cycle, sans chevauchement. */
@SpringBootTest
class CycliqueOccurrencesTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Autowired TriggerScheduler triggerScheduler;
    @Autowired Engine engine;
    @Autowired RunScheduler runScheduler;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ChainLinkRepository linkRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired MeterRegistry registry;

    private Environment app;
    private Job job;

    /** Jour fixe et lointain : aucune autre classe de test n'y produit. Chaque test prend son jour. */
    private static Instant debut(int jour) {
        return LocalDateTime.of(2040, 3, 1, 10, 0).plusDays(jour * 3L).atZone(PARIS).toInstant();
    }

    private Chain chaine(String nom) {
        if (app == null) {
            app = new Environment();
            app.setCode("CYC-" + N.incrementAndGet());
            app = environmentRepository.save(app);
            job = new Job();
            job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
            job.setName("job-" + app.getCode());
            job.setType(JobType.SHELL);
            job.setTaskPayload("sleep 3");
            job = jobRepository.save(job);
        }
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName(nom + "-" + N.incrementAndGet());
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        stepRepository.save(s);
        return c;
    }

    private JobTrigger cyclique(Chain c, Instant dernierTir) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(ScheduleType.CYCLIC);
        t.setCycleSeconds(60);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        t.setLastFiredAt(dernierTir);
        return triggerRepository.save(t);
    }

    private List<Production> productions(Chain c) {
        return productionRepository.findByChainIdOrderByDateProductionDesc(c.getId()).stream()
                .sorted(java.util.Comparator.comparingInt(Production::getOccurrence)).toList();
    }

    private void terminerTout(Chain c) {
        for (Production p : productions(c)) {
            Production f = productionRepository.findById(p.getId()).orElseThrow();
            f.setStatus(ProductionStatus.DONE_OK);
            f.setEndedAt(Instant.now());
            productionRepository.save(f);
        }
    }

    private double sautes(Chain c) {
        var compteur = registry.find("scheduler_cycles_sautes_total").tag("chaine", c.getName()).counter();
        return compteur == null ? 0 : compteur.count();
    }

    @Test
    void troisCyclesSuccessifsDonnentTroisOccurrences() {
        Chain a = chaine("A");
        Instant t0 = debut(0);
        JobTrigger t = cyclique(a, t0);
        for (int i = 1; i <= 3; i++) {
            triggerScheduler.computeProductions(t0.plusSeconds(60L * i));
            terminerTout(a); // le cycle précédent est fini avant le suivant
        }
        List<Production> ps = productions(a);
        assertThat(ps).extracting(Production::getOccurrence).containsExactly(0, 1, 2);
        assertThat(ps).extracting(Production::getDateProduction).containsOnly(ps.get(0).getDateProduction());
        assertThat(sautes(a)).isZero();
        t.setEnabled(false);
        triggerRepository.save(t);
    }

    @Test
    void creneauIgnoreCompteUneSeuleFoisQuandLeLotEstRejoue() {
        Chain a = chaine("A");
        Instant t0 = debut(4);
        JobTrigger t = cyclique(a, t0);
        triggerScheduler.computeProductions(t0.plusSeconds(60)); // occurrence 0, reste PENDING
        // déclencheur vers une chaîne inexistante dans le même lot : le lot est annulé puis rejoué un par un
        JobTrigger fantome = cyclique(a, t0);
        fantome.setTargetId(999_999L);
        fantome = triggerRepository.save(fantome);
        triggerScheduler.computeProductions(t0.plusSeconds(120)); // créneau ignoré, compté après commit seulement
        assertThat(sautes(a)).isEqualTo(1.0);
        fantome.setEnabled(false);
        triggerRepository.save(fantome);
        terminerTout(a);
        t.setEnabled(false);
        triggerRepository.save(t);
    }

    @Test
    void creneauPendantUneProductionActiveEstIgnore() {
        Chain a = chaine("A");
        Instant t0 = debut(1);
        JobTrigger t = cyclique(a, t0);
        triggerScheduler.computeProductions(t0.plusSeconds(60)); // occurrence 0, reste PENDING
        triggerScheduler.computeProductions(t0.plusSeconds(120)); // créneau ignoré
        assertThat(productions(a)).extracting(Production::getOccurrence).containsExactly(0);
        assertThat(sautes(a)).isEqualTo(1.0);
        terminerTout(a);
        triggerScheduler.computeProductions(t0.plusSeconds(180));
        assertThat(productions(a)).extracting(Production::getOccurrence).containsExactly(0, 1);
        t.setEnabled(false);
        triggerRepository.save(t);
    }

    @Test
    void fireEtCronRestentIdempotents() {
        Chain a = chaine("A");
        JobTrigger manuel = new JobTrigger();
        manuel.setTargetType(TargetType.CHAIN);
        manuel.setTargetId(a.getId());
        manuel.setScheduleType(ScheduleType.MANUAL);
        manuel.setEnabled(true);
        manuel = triggerRepository.save(manuel);
        Production p1 = engine.fire(manuel.getId());
        Production p2 = engine.fire(manuel.getId());
        assertThat(p2.getId()).isEqualTo(p1.getId());
        assertThat(p1.getOccurrence()).isZero();

        // lancement manuel d'un déclencheur CYCLIC : toujours idempotent, même après la fin de la production
        terminerTout(a);
        JobTrigger cyc = cyclique(a, Instant.now());
        Production p3 = engine.fire(cyc.getId());
        assertThat(p3.getId()).isEqualTo(p1.getId());
        assertThat(productions(a)).hasSize(1);
        cyc.setEnabled(false);
        triggerRepository.save(cyc);
    }

    @Test
    void lienEntreChaines_laFilleReprendLOccurrence_etLaBarriereVisePredecesseurDeMemeRang() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        linkRepository.save(new ChainLink(a.getId(), b.getId(), DependencyCondition.ON_SUCCESS));
        Instant t0 = debut(2);
        JobTrigger t = cyclique(a, t0);

        triggerScheduler.computeProductions(t0.plusSeconds(60));
        terminerTout(a);
        terminerTout(b);
        triggerScheduler.computeProductions(t0.plusSeconds(120));

        assertThat(productions(a)).extracting(Production::getOccurrence).containsExactly(0, 1);
        assertThat(productions(b)).extracting(Production::getOccurrence).containsExactly(0, 1);
        Production b1 = productions(b).get(1);
        assertThat(b1.getStatus()).isEqualTo(ProductionStatus.PENDING);

        // A occurrence 1 est active : B occurrence 1 attend (barrière sur la même occurrence), malgré A occurrence 0 terminée
        runScheduler.advance();
        List<Run> runsB1 = runRepository.findByProductionId(b1.getId());
        assertThat(runsB1).extracting(Run::getStatus).containsOnly(RunStatus.WAITING);
        t.setEnabled(false);
        triggerRepository.save(t);
    }
}
