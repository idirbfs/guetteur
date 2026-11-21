package com.homelab.app;

import com.homelab.app.scheduler.ExclusionMoteur;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exclusion des passages du moteur (#141) : le tick complet est prioritaire. Sous charge, l'avancement (réveil à chaque fin
 * de run) et les créneaux reprenaient le verrou en continu et le tick complet, qui abandonnait sur un verrou pris, ne
 * passait plus jamais (0 en 10 min au test de charge).
 */
class ExclusionMoteurTest {

    @Test
    void sansConcurrenceChaquePassageEntre() {
        ExclusionMoteur exclusion = new ExclusionMoteur();
        assertThat(exclusion.entrerSansAttente()).isTrue();
        exclusion.sortir();
        assertThat(exclusion.entrerComplet(10)).isTrue();
        exclusion.sortir();
    }

    @Test
    void unAvancementEnCoursBloqueUnSecondAvancement() throws Exception {
        ExclusionMoteur exclusion = new ExclusionMoteur();
        assertThat(exclusion.entrerSansAttente()).isTrue();
        try {
            assertThat(entreDepuisUnAutreFil(exclusion)).isFalse();
        } finally {
            exclusion.sortir();
        }
    }

    @Test
    void leTickCompletPasseMalgreDesAvancementsEnRafale() throws Exception {
        ExclusionMoteur exclusion = new ExclusionMoteur();
        AtomicBoolean arret = new AtomicBoolean();
        AtomicInteger avancements = new AtomicInteger();
        CountDownLatch demarre = new CountDownLatch(1);
        // rafale : un passage d'avancement de 20 ms, immédiatement suivi d'un autre (comme ReveilMoteur sous charge)
        Thread rafale = new Thread(() -> {
            while (!arret.get()) {
                if (exclusion.entrerSansAttente()) {
                    try {
                        demarre.countDown();
                        avancements.incrementAndGet();
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        return;
                    } finally {
                        exclusion.sortir();
                    }
                }
            }
        });
        rafale.start();
        try {
            assertThat(demarre.await(2, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 5; i++) {
                long debut = System.nanoTime();
                assertThat(exclusion.entrerComplet(2_000)).as("tick complet %d", i).isTrue();
                try {
                    // le verrou est à lui : aucun avancement ne peut entrer en même temps
                    assertThat(entreDepuisUnAutreFil(exclusion)).isFalse();
                } finally {
                    exclusion.sortir();
                }
                // il n'attend qu'au plus la fin du passage en cours (20 ms), pas la fin de la rafale
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - debut)).isLessThan(1_000);
                Thread.sleep(50);
            }
            assertThat(avancements.get()).as("l'avancement continue entre deux ticks complets").isGreaterThan(5);
        } finally {
            arret.set(true);
            rafale.join(2_000);
        }
    }

    @Test
    void pendantLAttenteDuTickCompletLesAvancementsCedent() throws Exception {
        ExclusionMoteur exclusion = new ExclusionMoteur();
        assertThat(exclusion.entrerSansAttente()).isTrue(); // un avancement long tient le verrou
        AtomicBoolean completEntre = new AtomicBoolean();
        Thread complet = new Thread(() -> {
            if (exclusion.entrerComplet(5_000)) {
                completEntre.set(true);
                exclusion.sortir();
            }
        });
        complet.start();
        long limite = System.currentTimeMillis() + 2_000;
        while (!exclusion.completEnAttente() && System.currentTimeMillis() < limite) {
            Thread.sleep(5);
        }
        assertThat(exclusion.completEnAttente()).isTrue();
        exclusion.sortir(); // fin de l'avancement long
        // tant que le tick complet attend ou travaille, un nouvel avancement cède
        complet.join(2_000);
        assertThat(completEntre.get()).isTrue();
        assertThat(exclusion.completEnAttente()).isFalse();
        assertThat(exclusion.entrerSansAttente()).isTrue();
        exclusion.sortir();
    }

    @Test
    void leTickCompletAbandonneApresSonDelai() throws Exception {
        ExclusionMoteur exclusion = new ExclusionMoteur();
        CountDownLatch tenu = new CountDownLatch(1);
        CountDownLatch liberer = new CountDownLatch(1);
        Thread long_ = new Thread(() -> {
            exclusion.entrerSansAttente();
            tenu.countDown();
            try {
                liberer.await();
            } catch (InterruptedException ignored) {
                // fin du test
            } finally {
                exclusion.sortir();
            }
        });
        long_.start();
        assertThat(tenu.await(2, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(exclusion.entrerComplet(100)).isFalse();
            assertThat(exclusion.completEnAttente()).as("plus d'attente annoncée après abandon").isFalse();
        } finally {
            liberer.countDown();
            long_.join(2_000);
        }
    }

    /** Le verrou est réentrant (comme l'ancien {@code ReentrantLock}) : l'exclusion se vérifie depuis un autre fil. */
    private static boolean entreDepuisUnAutreFil(ExclusionMoteur exclusion) throws InterruptedException {
        AtomicBoolean entre = new AtomicBoolean();
        Thread t = new Thread(() -> {
            if (exclusion.entrerSansAttente()) {
                entre.set(true);
                exclusion.sortir();
            }
        });
        t.start();
        t.join(2_000);
        return entre.get();
    }
}
