package com.homelab.app.scheduler;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Réveil du moteur à l'heure exacte du prochain créneau (CRON / CYCLIC) : sans lui, un créneau n'est vu qu'au tick
 * complet suivant (jusqu'à {@code scheduler.tick-ms} de retard). Après chaque tick complet, {@link #planifier()} calcule le
 * prochain créneau ({@link TriggerScheduler#prochainCreneau}) et programme un passage {@link Engine#tickCreneaux()} à cet
 * instant, puis se reprogramme. Le tick complet reste le filet (déclencheur créé entre-temps, réveil manqué).
 * <p>
 * Aucune décision de sûreté ici : le passage passe par le même verrou local et le même lease que le tick, donc seule
 * l'instance porteuse du lease crée des productions, et jamais deux passages en même temps. Un réveil en avance ou en
 * double est sans effet (créneaux évalués sur {@code (lastFiredAt, maintenant]}, idempotent).
 * Désactivable : {@code scheduler.reveil-creneaux.enabled=false}.
 */
@Component
@ConditionalOnProperty(name = {"scheduler.enabled", "scheduler.reveil-creneaux.enabled"}, havingValue = "true", matchIfMissing = true)
public class ReveilCreneaux {

    private static final Logger log = LoggerFactory.getLogger(ReveilCreneaux.class);

    /** Marge après l'instant du créneau : l'horloge du réveil ne doit jamais devancer celle du créneau. */
    static final long MARGE_MS = 15;
    /** Nouvel essai quand un tick tourne déjà. */
    static final long REESSAI_MS = 100;

    private final Engine engine;
    private final TriggerScheduler triggerScheduler;
    private final ClockService clock;
    private final ScheduledExecutorService planificateur = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "moteur-reveil-creneaux");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> prevu;

    public ReveilCreneaux(Engine engine, TriggerScheduler triggerScheduler, ClockService clock) {
        this.engine = engine;
        this.triggerScheduler = triggerScheduler;
        this.clock = clock;
    }

    /** Délai (ms) avant le réveil d'un créneau, marge comprise (jamais négatif). Visible pour les tests. */
    static long delaiMs(Instant maintenant, Instant creneau) {
        return Math.max(0, Duration.between(maintenant, creneau).toMillis()) + MARGE_MS;
    }

    /** Programme le réveil du prochain créneau (remplace le précédent). Ne lève jamais : le tick prend le relais. */
    public synchronized void planifier() {
        try {
            if (prevu != null) {
                prevu.cancel(false);
                prevu = null;
            }
            Instant maintenant = clock.now();
            Optional<Instant> prochain = triggerScheduler.prochainCreneau(maintenant);
            if (prochain.isEmpty() || planificateur.isShutdown()) {
                return;
            }
            prevu = planificateur.schedule(this::reveiller, delaiMs(maintenant, prochain.get()), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.warn("Planification du réveil des créneaux impossible (le tick complet prendra le relais)", e);
        }
    }

    private void reveiller() {
        try {
            if (engine.tickCreneaux() == ReveilMoteur.Resultat.OCCUPE) {
                synchronized (this) {
                    if (!planificateur.isShutdown()) {
                        prevu = planificateur.schedule(this::reveiller, REESSAI_MS, TimeUnit.MILLISECONDS);
                    }
                }
                return;
            }
        } catch (RuntimeException e) {
            log.warn("Réveil des créneaux en échec (le tick complet prendra le relais)", e);
        }
        planifier();
    }

    @PreDestroy
    public void arreter() {
        planificateur.shutdownNow();
    }
}
