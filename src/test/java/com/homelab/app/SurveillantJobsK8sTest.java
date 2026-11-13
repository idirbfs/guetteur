package com.homelab.app;

import com.homelab.app.scheduler.SurveillantJobsK8s;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Surveillance des Jobs K8s : un Job terminé réveille le moteur ; watch coupé, réveil de secours périodique puis
 * reconnexion ; la fermeture volontaire d'un watch n'est pas une coupure. Le cluster est remplacé par un « ouvreur » factice.
 */
class SurveillantJobsK8sTest {

    /** Faux cluster : mémorise les watchs ouverts et laisse le test émettre des évènements ou les fermer. */
    private static class FauxCluster implements SurveillantJobsK8s.Ouvreur {
        final List<Consumer<Job>> evenements = new CopyOnWriteArrayList<>();
        final List<Consumer<Throwable>> fermetures = new CopyOnWriteArrayList<>();
        final AtomicInteger fermesParNous = new AtomicInteger();
        volatile int echecsRestants;
        final AtomicInteger tentatives = new AtomicInteger();

        @Override
        public AutoCloseable ouvrir(Consumer<Job> surJob, Consumer<Throwable> surFermeture) {
            tentatives.incrementAndGet();
            if (echecsRestants > 0) {
                echecsRestants--;
                throw new RuntimeException("API injoignable");
            }
            evenements.add(surJob);
            fermetures.add(surFermeture);
            return () -> {
                fermesParNous.incrementAndGet();
                // un vrai watch signale sa propre fermeture : elle ne doit pas passer pour une coupure
                surFermeture.accept(null);
            };
        }

        Consumer<Job> dernier() {
            return evenements.get(evenements.size() - 1);
        }
    }

    private final AtomicInteger reveils = new AtomicInteger();
    private SurveillantJobsK8s surveillant;

    @AfterEach
    void arreter() {
        if (surveillant != null) {
            surveillant.arreter();
        }
    }

    private SurveillantJobsK8s demarrer(FauxCluster cluster, long delaiMs) {
        surveillant = new SurveillantJobsK8s(cluster, reveils::incrementAndGet, delaiMs);
        surveillant.demarrer();
        return surveillant;
    }

    private static Job job(Integer reussis, Integer echoues, Integer actifs) {
        return new JobBuilder().withNewMetadata().withName("sched-run-1").endMetadata()
                .withNewStatus().withSucceeded(reussis).withFailed(echoues).withActive(actifs).endStatus().build();
    }

    private static void attendre(java.util.function.BooleanSupplier condition, long maxMs) throws InterruptedException {
        long fin = System.currentTimeMillis() + maxMs;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
    }

    @Test
    void unJobTermineReveilleLeMoteurTandisQuUnJobEnCoursNeLeReveillePas() throws Exception {
        FauxCluster cluster = new FauxCluster();
        demarrer(cluster, 500);
        attendre(() -> surveillant.estConnecte(), 2000);
        int apresConnexion = reveils.get();

        cluster.dernier().accept(job(null, null, 1));   // en cours
        cluster.dernier().accept(job(null, null, null)); // créé
        assertThat(reveils.get()).as("ni création ni exécution ne réveillent").isEqualTo(apresConnexion);

        cluster.dernier().accept(job(1, null, null));   // réussi
        assertThat(reveils.get()).isEqualTo(apresConnexion + 1);
        cluster.dernier().accept(job(null, 1, null));   // échoué
        assertThat(reveils.get()).isEqualTo(apresConnexion + 2);
    }

    @Test
    void laConnexionReveilleUneFoisPourRattraperLesFinsManquees() throws Exception {
        FauxCluster cluster = new FauxCluster();
        demarrer(cluster, 500);
        attendre(() -> surveillant.estConnecte(), 2000);

        assertThat(surveillant.estConnecte()).isTrue();
        assertThat(reveils.get()).isEqualTo(1);
        Thread.sleep(700);
        assertThat(reveils.get()).as("watch connecté : aucun réveil de secours").isEqualTo(1);
    }

    @Test
    void watchCoupeReveilDeSecoursPuisReconnexion() throws Exception {
        FauxCluster cluster = new FauxCluster();
        demarrer(cluster, 20);
        attendre(() -> surveillant.estConnecte(), 2000);
        int avant = reveils.get();

        cluster.fermetures.get(0).accept(new RuntimeException("too old resource version"));
        assertThat(surveillant.estConnecte()).isFalse();

        // reconnecté, avec un réveil de rattrapage ; le watch coupé a déclenché des réveils de secours
        attendre(() -> cluster.tentatives.get() >= 2 && surveillant.estConnecte(), 3000);
        assertThat(surveillant.estConnecte()).isTrue();
        assertThat(cluster.tentatives.get()).isEqualTo(2);
        assertThat(reveils.get()).isGreaterThan(avant);

        // l'ancien watch (fermé par nous à la reconnexion) ne provoque pas de nouvelle coupure
        Thread.sleep(150);
        assertThat(cluster.tentatives.get()).isEqualTo(2);
        assertThat(surveillant.estConnecte()).isTrue();
    }

    @Test
    void apiInjoignableReveilDeSecoursPeriodiqueEtNouvellesTentatives() throws Exception {
        FauxCluster cluster = new FauxCluster();
        cluster.echecsRestants = 3;
        demarrer(cluster, 20);

        attendre(() -> surveillant.estConnecte(), 3000);

        assertThat(surveillant.estConnecte()).isTrue();
        assertThat(cluster.tentatives.get()).isEqualTo(4);
        // pendant les échecs (20 + 40 + 80 ms), le moteur a été réveillé plusieurs fois par le secours
        assertThat(reveils.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void lArretFermeLeWatchSansReconnexion() throws Exception {
        FauxCluster cluster = new FauxCluster();
        demarrer(cluster, 20);
        attendre(() -> surveillant.estConnecte(), 2000);

        surveillant.arreter();
        Thread.sleep(150);

        assertThat(cluster.fermesParNous.get()).isEqualTo(1);
        assertThat(cluster.tentatives.get()).isEqualTo(1);
    }
}
