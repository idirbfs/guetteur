package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Tâches périodiques du canal sur un thread à part ({@code temps-reel-planif}), indépendant du planificateur du
 * moteur (un tick long ne retarde pas un battement) : battement des sessions, balayage des jetons expirés et
 * des clients muets, lecture et purge de l'outbox.
 */
@Component
class PlanificateurTempsReel {

    private static final Logger log = LoggerFactory.getLogger(PlanificateurTempsReel.class);

    private final ConcentrateurSessions concentrateur;
    private final TempsReelProperties proprietes;
    private final ClockService clock;
    private final RelaisOutbox outbox;
    private ScheduledExecutorService planif;

    PlanificateurTempsReel(ConcentrateurSessions concentrateur, TempsReelProperties proprietes, ClockService clock,
                           RelaisOutbox outbox) {
        this.concentrateur = concentrateur;
        this.proprietes = proprietes;
        this.clock = clock;
        this.outbox = outbox;
    }

    @PostConstruct
    void demarrer() {
        if (!proprietes.isEnabled()) {
            return;
        }
        planif = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "temps-reel-planif");
            t.setDaemon(true);
            return t;
        });
        long battementMs = proprietes.getHeartbeatMs();
        long delaiMuetNanos = TimeUnit.MILLISECONDS.toNanos(3 * battementMs);
        planifier(concentrateur::battement, battementMs, battementMs);
        planifier(() -> concentrateur.balayer(clock.now(), delaiMuetNanos), 1000, 1000);
        if (proprietes.isOutboxEnabled()) {
            if (outbox.actif()) {
                planifier(outbox::lire, proprietes.getOutboxPollMs(), proprietes.getOutboxPollMs());
            }
            planifier(outbox::purger, 60_000, 60_000); // aussi en mode redis : vide les lignes d'avant la bascule
        }
    }

    /** Une exception ne doit jamais annuler la répétition d'une tâche. */
    void planifier(Runnable tache, long departMs, long periodeMs) {
        planif.scheduleWithFixedDelay(() -> {
            try {
                tache.run();
            } catch (RuntimeException e) {
                log.warn("Tâche temps réel en échec ({})", e.getClass().getSimpleName());
            }
        }, departMs, periodeMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (planif != null) {
            planif.shutdownNow();
        }
    }
}
