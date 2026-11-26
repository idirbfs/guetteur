package com.homelab.app.creation;

import com.homelab.app.JobsDeTest;
import com.homelab.app.domain.*;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.moteur.ContrePressionMoteur;
import com.homelab.app.execution.moteur.ObservateurRetardDemarrage;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.TriggerScheduler;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contre-pression globale (#259) dans la création des productions (mode redis, magasin en mémoire) : créneaux CYCLIC ignorés
 * et comptés avec le motif {@code contre_pression}, CRON jamais freiné, comportement inchangé quand la fonction est désactivée.
 */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class ContrePressionCreationTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    /** Créneau de référence (cycle de 30 s aligné sur minuit) : jour lointain, aucune autre classe n'y produit. */
    private static final Instant T = LocalDateTime.of(2049, 5, 18, 12, 0, 30).atZone(PARIS).toInstant();
    /** Date de production : jour du créneau moins 1 (décalage par défaut des déclencheurs). */
    private static final LocalDate JOUR = LocalDateTime.ofInstant(T, PARIS).toLocalDate().minusDays(1);

    static class Horloge extends Clock {
        volatile Instant fige;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return fige != null ? fige : Instant.now(); }
    }

    @TestConfiguration
    static class Config {
        @Bean
        @Primary
        Horloge horlogeDeTest() {
            return new Horloge();
        }
    }

    @Autowired Horloge horloge;
    @Autowired ClockService clock;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired SchedulerProperties properties;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired MagasinExecutions magasin;
    @Autowired MeterRegistry registry;
    @Autowired ObservateurRetardDemarrage observateur;
    @Autowired ContrePressionMoteur contrePression;

    private Environment app;
    private Job job;
    private final List<Chain> creees = new ArrayList<>();

    @BeforeEach
    void init() {
        triggerRepository.findAll().forEach(t -> {
            t.setEnabled(false);
            triggerRepository.save(t);
        });
        app = new Environment();
        app.setCode("CPR-" + N.incrementAndGet());
        app = environmentRepository.save(app);
        job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        horloge.fige = T.plusSeconds(1);
        SchedulerProperties.Moteur.ContrePression cfg = properties.getMoteur().getContrePression();
        cfg.setRetardEntreeMs(60_000);
        cfg.setRetardSortieMs(15_000);
        cfg.setDureeMinimaleMs(0);
        cfg.setFenetreMs(10_000);
    }

    @AfterEach
    void fin() {
        for (Chain c : creees) {
            magasin.supprimerProductionsDeLaChaine(c.getId());
            triggerRepository.deleteAll(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, c.getId()));
        }
        creees.clear();
        properties.getMoteur().getContrePression().setEnabled(false);
        contrePression.active(clock.now()); // désactivée : état remis à inactif, prochaine mesure immédiate
        horloge.fige = null;
    }

    private Chain chaine() {
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName("chaine-" + N.incrementAndGet());
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        stepRepository.save(s);
        creees.add(c);
        return c;
    }

    private JobTrigger cyclique(Chain c) {
        JobTrigger t = declencheur(c, ScheduleType.CYCLIC);
        t.setCycleSeconds(30);
        t.setLastFiredAt(T.minusSeconds(15));
        return triggerRepository.save(t);
    }

    private JobTrigger cron(Chain c) {
        JobTrigger t = declencheur(c, ScheduleType.CRON);
        t.setCronExpression("30 0 12 * * *");
        t.setLastFiredAt(T.minusSeconds(3600));
        return triggerRepository.save(t);
    }

    private JobTrigger declencheur(Chain c, ScheduleType type) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(type);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        return t;
    }

    /** Démarrages en retard observés par le moteur (comme si la file de prêts attendait 2 min). */
    private void retardObserve(long ms) {
        observateur.enregistrer(ms, clock.now(), properties.getMoteur().getContrePression().getFenetreMs());
    }

    private double sautes(Chain c, String motif) {
        var compteur = registry.find("scheduler_cycles_sautes_total")
                .tags("environnement", app.getCode(), "chaine", c.getName(), "motif", motif).counter();
        return compteur == null ? 0 : compteur.count();
    }

    private double jauge() {
        return registry.get("scheduler_contre_pression_active").gauge().value();
    }

    @Test
    void desactiveeParDefautRienNeChange() {
        assertThat(properties.getMoteur().getContrePression().isEnabled()).isFalse();
        Chain c = chaine();
        cyclique(c);
        retardObserve(600_000);

        triggerScheduler.computeProductions(clock.now());

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);
        assertThat(sautes(c, "contre_pression")).isZero();
        assertThat(jauge()).isZero();
    }

    @Test
    void activeLesCreneauxCycliquesSontIgnoresEtComptes() {
        properties.getMoteur().getContrePression().setEnabled(true);
        Chain cyc = chaine();
        cyclique(cyc);
        Chain quotidienne = chaine();
        cron(quotidienne);
        retardObserve(120_000);

        triggerScheduler.computeProductions(clock.now());

        assertThat(magasin.derniereOccurrence(cyc.getId(), JOUR)).isEmpty();
        assertThat(sautes(cyc, "contre_pression")).isEqualTo(1.0);
        assertThat(sautes(cyc, "limite")).isZero();
        // CRON jamais freiné
        assertThat(magasin.derniereOccurrence(quotidienne.getId(), JOUR)).hasValue(0);
        assertThat(jauge()).isEqualTo(1.0);
    }

    @Test
    void retourALaNormaleLesCreneauxReprennent() {
        properties.getMoteur().getContrePression().setEnabled(true);
        Chain c = chaine();
        cyclique(c);
        retardObserve(120_000);
        triggerScheduler.computeProductions(clock.now());
        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).isEmpty();

        // créneau suivant (T + 30 s) : plus aucun démarrage en retard depuis deux fenêtres, durée minimale nulle
        horloge.fige = T.plusSeconds(31);
        triggerScheduler.computeProductions(clock.now());

        assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).hasValue(0);
        assertThat(sautes(c, "contre_pression")).isEqualTo(1.0);
        assertThat(jauge()).isZero();
    }

    @Test
    void creneauAnticipeNonCompteTantQuIlNestPasPasse() {
        properties.getMoteur().getContrePression().setEnabled(true);
        properties.getCreneaux().setAnticipationMs(60_000);
        try {
            Chain c = chaine();
            cyclique(c);
            horloge.fige = T.minusSeconds(5); // le créneau T est à venir (anticipé)
            retardObserve(120_000);

            triggerScheduler.computeProductions(clock.now());

            assertThat(magasin.derniereOccurrence(c.getId(), JOUR)).isEmpty();
            assertThat(sautes(c, "contre_pression")).isZero();
            assertThat(triggerScheduler.creneauxBloques()).isTrue(); // réévalué à son heure
        } finally {
            properties.getCreneaux().setAnticipationMs(0);
        }
    }
}
