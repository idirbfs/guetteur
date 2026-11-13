package com.homelab.app.scheduler;

import com.homelab.app.scheduler.run.executors.K8sJobExecutor;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Surveille les Jobs Kubernetes de l'ordonnanceur (watch) et réveille le moteur dès qu'un Job se termine, au lieu
 * d'attendre le tick : la fin d'un pod est vue en quelques millisecondes.
 * <p>
 * Le watch est une optimisation, jamais une obligation : tant qu'il est coupé (API injoignable, ressource expirée), le
 * moteur est réveillé toutes les {@code scheduler.k8s.watch-delai-ms} (500 ms) et relit l'état des Jobs par sa lecture
 * groupée ; la reconnexion est retentée (délai doublé jusqu'à 5 s). À chaque (re)connexion, un réveil rattrape les
 * évènements manqués pendant la coupure. Le tick reste le filet de sécurité.
 */
@Component
@ConditionalOnProperty(name = {"scheduler.enabled", "scheduler.k8s.enabled"}, havingValue = "true")
public class SurveillantJobsK8s {

    private static final Logger log = LoggerFactory.getLogger(SurveillantJobsK8s.class);
    private static final long REPRISE_MAX_MS = 5000;

    /** Ouverture d'un watch (isolée pour les tests). */
    @FunctionalInterface
    public interface Ouvreur {
        AutoCloseable ouvrir(Consumer<Job> surJob, Consumer<Throwable> surFermeture) throws Exception;
    }

    private final Ouvreur ouvreur;
    private final Runnable reveil;
    private final long delaiMs;
    private final ScheduledExecutorService fil = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "k8s-watch");
        t.setDaemon(true);
        return t;
    });

    private volatile boolean connecte;
    private volatile boolean actif = true;
    private volatile AutoCloseable watch;
    /** Numéro du watch courant : la fermeture d'un watch périmé (fermé par nous) est ignorée. */
    private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
    // état touché seulement par le thread « k8s-watch »
    private long attenteReprise;
    private boolean coupureSignalee;

    @Autowired
    public SurveillantJobsK8s(K8sJobExecutor executor, ReveilMoteur reveilMoteur, SchedulerProperties properties) {
        this(executor::surveillerJobs, reveilMoteur::demander, properties.getK8s().getWatchDelaiMs());
    }

    public SurveillantJobsK8s(Ouvreur ouvreur, Runnable reveil, long delaiMs) {
        this.ouvreur = ouvreur;
        this.reveil = reveil;
        this.delaiMs = Math.max(1, delaiMs);
        this.attenteReprise = this.delaiMs;
    }

    @PostConstruct
    public void demarrer() {
        fil.execute(this::ouvrir);
        // réveil de secours : tant que le watch est coupé, le moteur relit l'état des Jobs à cette période
        fil.scheduleWithFixedDelay(this::secours, delaiMs, delaiMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void arreter() {
        actif = false;
        fil.shutdownNow();
        fermerWatch();
    }

    public boolean estConnecte() {
        return connecte;
    }

    private void secours() {
        if (actif && !connecte) {
            reveil.run();
        }
    }

    private void ouvrir() {
        if (!actif) {
            return;
        }
        try {
            fermerWatch();
            long numero = generation.incrementAndGet();
            watch = ouvreur.ouvrir(this::surJob, cause -> surFermeture(numero, cause));
            connecte = true;
            attenteReprise = delaiMs;
            if (coupureSignalee) {
                log.info("Watch des Jobs K8s rétabli");
                coupureSignalee = false;
            }
            reveil.run(); // rattrape les fins de Jobs survenues pendant la coupure
        } catch (Exception e) {
            connecte = false;
            if (!coupureSignalee) {
                log.warn("Watch des Jobs K8s indisponible ({}), réveil de secours toutes les {} ms", e.getMessage(), delaiMs);
                coupureSignalee = true;
            }
            programmerReprise();
        }
    }

    /** Évènement d'un Job : seule sa fin (réussi ou échoué) réveille le moteur. */
    void surJob(Job job) {
        Integer reussis = job.getStatus() != null ? job.getStatus().getSucceeded() : null;
        Integer echoues = job.getStatus() != null ? job.getStatus().getFailed() : null;
        if ((reussis != null && reussis >= 1) || (echoues != null && echoues >= 1)) {
            reveil.run();
        }
    }

    void surFermeture(long numero, Throwable cause) {
        if (!actif || numero != generation.get()) {
            return; // arrêt en cours, ou fermeture d'un ancien watch
        }
        connecte = false;
        try {
            fil.execute(() -> {
                if (!coupureSignalee) {
                    log.warn("Watch des Jobs K8s fermé ({}), reconnexion", cause == null ? "fin normale" : cause.getMessage());
                    coupureSignalee = true;
                }
                programmerReprise();
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // arrêt en cours
        }
    }

    private void programmerReprise() {
        if (!actif) {
            return;
        }
        long attente = attenteReprise;
        attenteReprise = Math.min(REPRISE_MAX_MS, attenteReprise * 2);
        try {
            fil.schedule(this::ouvrir, attente, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // arrêt en cours
        }
    }

    private void fermerWatch() {
        generation.incrementAndGet(); // la fermeture qui suit n'est pas une coupure
        AutoCloseable w = watch;
        watch = null;
        if (w != null) {
            try {
                w.close();
            } catch (Exception e) {
                log.debug("Fermeture du watch", e);
            }
        }
    }
}
