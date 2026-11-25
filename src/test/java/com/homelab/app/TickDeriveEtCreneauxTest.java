package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.SchedulerTickRunner;
import com.homelab.app.scheduler.TriggerScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Dérive du tick complet (mesuré du début au début) et calcul du prochain créneau pour le réveil à l'heure. */
@SpringBootTest
class TickDeriveEtCreneauxTest {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    @Autowired TriggerScheduler triggerScheduler;
    @Autowired SchedulerProperties properties;
    @Autowired SchedulerMetrics metrics;

    /** Moteur factice : chaque tick complet « dure » 5 s sur l'horloge monotone simulée. */
    private static class MoteurLent extends Engine {
        final List<Long> debuts = new ArrayList<>();
        final AtomicLong nano;

        MoteurLent(AtomicLong nano) {
            super(null, null, null, null, null, null, null);
            this.nano = nano;
        }

        @Override
        public boolean tick() {
            debuts.add(nano.get());
            nano.addAndGet(5_000_000_000L);
            return true;
        }

        @Override
        public boolean tickRapide() {
            return false;
        }
    }

    @Test
    void lIntervalleDesTicksCompletsSeMesureDeDebutEnDebut() {
        boolean actif = properties.isEnabled();
        long tickMs = properties.getTickMs();
        long rapideMs = properties.getTickFastMs();
        properties.setEnabled(true);
        properties.setTickMs(30_000);
        properties.setTickFastMs(2_000);
        try {
            AtomicLong nano = new AtomicLong(1_000_000_000L);
            MoteurLent moteur = new MoteurLent(nano);
            SchedulerTickRunner runner = new SchedulerTickRunner(moteur, properties, metrics, nano::get);
            // le runner passe toutes les 2 s : on simule 70 s
            for (int i = 0; i < 35; i++) {
                runner.tickScheduled();
                nano.addAndGet(2_000_000_000L);
            }
            List<Long> d = moteur.debuts;
            assertThat(d.size()).isGreaterThanOrEqualTo(2);
            for (int i = 1; i < d.size(); i++) {
                long ecartS = (d.get(i) - d.get(i - 1)) / 1_000_000_000L;
                // avant correction : 30 s + 5 s de durée du tick (35+) ; maintenant 30 s au plus la granularité du passage (2 s + durée)
                assertThat(ecartS).as("intervalle %d", i).isLessThanOrEqualTo(32);
            }
        } finally {
            properties.setEnabled(actif);
            properties.setTickMs(tickMs);
            properties.setTickFastMs(rapideMs);
        }
    }

    /** Moteur dont le tick complet n'obtient pas le verrou les {@code refus} premières fois (#141). */
    private static class MoteurOccupe extends Engine {
        int refus;
        int tentatives;
        int rapides;

        MoteurOccupe(int refus) {
            super(null, null, null, null, null, null, null);
            this.refus = refus;
        }

        @Override
        public boolean tick() {
            tentatives++;
            return refus-- <= 0;
        }

        @Override
        public boolean tickRapide() {
            rapides++;
            return false;
        }
    }

    @Test
    void unTickCompletSansVerrouEstRetenteAuPassageSuivant() {
        boolean actif = properties.isEnabled();
        long tickMs = properties.getTickMs();
        long rapideMs = properties.getTickFastMs();
        properties.setEnabled(true);
        properties.setTickMs(30_000);
        properties.setTickFastMs(2_000);
        try {
            AtomicLong nano = new AtomicLong(1_000_000_000L);
            MoteurOccupe moteur = new MoteurOccupe(2);
            SchedulerTickRunner runner = new SchedulerTickRunner(moteur, properties, metrics, nano::get);
            for (int i = 0; i < 3; i++) {
                runner.tickScheduled();
                nano.addAndGet(2_000_000_000L);
            }
            // avant #141 : une seule tentative, puis 30 s de ticks rapides sans tick complet
            assertThat(moteur.tentatives).as("retenté à chaque passage jusqu'à obtenir le verrou").isEqualTo(3);
            assertThat(moteur.rapides).isZero();
            runner.tickScheduled(); // le 3e a tourné : le suivant est un tick rapide
            assertThat(moteur.tentatives).isEqualTo(3);
            assertThat(moteur.rapides).isEqualTo(1);
        } finally {
            properties.setEnabled(actif);
            properties.setTickMs(tickMs);
            properties.setTickFastMs(rapideMs);
        }
    }

    private JobTrigger cyclique(int cycle, LocalTime debut, LocalTime fin) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(1L);
        t.setScheduleType(ScheduleType.CYCLIC);
        t.setCycleSeconds(cycle);
        t.setWindowStartTime(debut);
        t.setWindowEndTime(fin);
        t.setEnabled(true);
        return t;
    }

    private static Instant paris(int h, int m, int s) {
        return LocalDateTime.of(2041, 5, 6, h, m, s).atZone(PARIS).toInstant();
    }

    @Test
    void prochainCreneauCycliqueEntreDeuxTicks() {
        JobTrigger t = cyclique(60, null, null);
        // 10:00:31 -> le créneau de 10:01:00 tombe entre deux ticks de 30 s
        assertThat(triggerScheduler.prochainCreneau(t, paris(10, 0, 31), PARIS)).isEqualTo(paris(10, 1, 0));
        // pile sur un créneau : le suivant est strictement après
        assertThat(triggerScheduler.prochainCreneau(t, paris(10, 1, 0), PARIS)).isEqualTo(paris(10, 2, 0));
    }

    @Test
    void prochainCreneauRespecteLaFenetreEtLeJourSuivant() {
        JobTrigger t = cyclique(600, LocalTime.of(8, 0), LocalTime.of(9, 0));
        assertThat(triggerScheduler.prochainCreneau(t, paris(7, 0, 0), PARIS)).isEqualTo(paris(8, 0, 0));
        assertThat(triggerScheduler.prochainCreneau(t, paris(8, 55, 0), PARIS)).isEqualTo(paris(9, 0, 0));
        // fenêtre close : prochain créneau = ouverture du lendemain
        assertThat(triggerScheduler.prochainCreneau(t, paris(9, 0, 0), PARIS))
                .isEqualTo(paris(8, 0, 0).plusSeconds(86_400));
    }

    @Test
    void prochainCreneauCronEtDeclencheursSansCreneau() {
        JobTrigger cron = new JobTrigger();
        cron.setTargetType(TargetType.CHAIN);
        cron.setTargetId(1L);
        cron.setScheduleType(ScheduleType.CRON);
        cron.setCronExpression("0 30 14 * * *");
        cron.setEnabled(true);
        assertThat(triggerScheduler.prochainCreneau(cron, paris(10, 0, 0), PARIS)).isEqualTo(paris(14, 30, 0));

        JobTrigger manuel = cyclique(60, null, null);
        manuel.setScheduleType(ScheduleType.MANUAL);
        assertThat(triggerScheduler.prochainCreneau(manuel, paris(10, 0, 0), PARIS)).isNull();
        JobTrigger inactif = cyclique(60, null, null);
        inactif.setEnabled(false);
        assertThat(triggerScheduler.prochainCreneau(inactif, paris(10, 0, 0), PARIS)).isNull();
    }

    @Test
    void etalementCycliqueDecaleLaGrilleDeChaqueDeclencheurSansSortirDuPas() {
        boolean avant = properties.getCreneaux().isEtalementCyclique();
        properties.getCreneaux().setEtalementCyclique(true);
        try {
            java.util.Set<Long> decalages = new java.util.HashSet<>();
            for (long id = 1; id <= 200; id++) {
                JobTrigger t = cyclique(300, null, null);
                org.springframework.test.util.ReflectionTestUtils.setField(t, "id", id);
                Instant premier = triggerScheduler.prochainCreneau(t, paris(10, 0, 0).minusSeconds(1), PARIS);
                decalages.add(Math.floorMod(premier.getEpochSecond() - paris(0, 0, 0).getEpochSecond(), 300L));
                // déterministe : même créneau à chaque appel, grille de pas 300 s
                assertThat(triggerScheduler.prochainCreneau(t, paris(10, 0, 0).minusSeconds(1), PARIS)).isEqualTo(premier);
                Instant suivant = triggerScheduler.prochainCreneau(t, premier, PARIS);
                assertThat(suivant).isEqualTo(premier.plusSeconds(300));
            }
            assertThat(decalages.size()).as("200 déclencheurs, de nombreux décalages distincts").isGreaterThan(100);
        } finally {
            properties.getCreneaux().setEtalementCyclique(avant);
        }
    }

    @Test
    void sansEtalementTousLesDeclencheursDeMemePasTirentEnMemeTemps() {
        assertThat(properties.getCreneaux().isEtalementCyclique()).isFalse();
        JobTrigger a = cyclique(300, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(a, "id", 1L);
        JobTrigger b = cyclique(300, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(b, "id", 2L);
        assertThat(triggerScheduler.prochainCreneau(a, paris(10, 0, 1), PARIS))
                .isEqualTo(triggerScheduler.prochainCreneau(b, paris(10, 0, 1), PARIS));
    }
}
