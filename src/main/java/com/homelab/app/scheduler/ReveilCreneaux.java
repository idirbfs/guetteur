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
 * Création anticipée ({@code scheduler.creneaux.anticipation-ms} > 0) : deux réveils par créneau T. Le premier, à
 * {@code T - anticipation}, crée les productions du créneau (passage {@link Engine#tickCreneaux()}, les runs restent WAITING) ;
 * le second, à T exactement, ne fait qu'avancer ({@link Engine#essayerAvancement()}) : les têtes passent PENDING puis RUNNING
 * par lot, sans recalcul des déclencheurs. Si la création n'a pas pu se faire d'avance (cycle précédent encore actif, réveil
 * manqué), le réveil de T refait le passage complet. Avec 0, un seul réveil à T (comportement historique).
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
    private final SchedulerProperties properties;
    /** Dernier créneau pour lequel un passage de création a été tenté par ce réveil (évite de reboucler s'il n'a rien pu faire). */
    private Instant creneauTente;
    private final ScheduledExecutorService planificateur = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "moteur-reveil-creneaux");
        t.setDaemon(true);
        return t;
    });
    private ScheduledFuture<?> prevu;

    private enum Action { CREATION, AVANCE }

    public ReveilCreneaux(Engine engine, TriggerScheduler triggerScheduler, ClockService clock, SchedulerProperties properties) {
        this.properties = properties;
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
            Instant creneau = prochain.get();
            long anticipation = properties.getCreneaux().getAnticipationMs();
            Instant couvert = triggerScheduler.couvertJusqua();
            // un horizon au-delà de maintenant + anticipation ne vient pas d'un passage réel (horloge reculée) : ignoré
            boolean creee = anticipation > 0
                    && (creneau.equals(creneauTente)
                    || (!couvert.isBefore(creneau) && !couvert.isAfter(maintenant.plusMillis(anticipation))));
            Action action = creee ? Action.AVANCE : Action.CREATION;
            // création : à T - anticipation (tout de suite si on est déjà dans la fenêtre) ; avancement : à T
            Instant instant = creee ? creneau : creneau.minusMillis(anticipation);
            prevu = planificateur.schedule(() -> reveiller(action, creneau), delaiMs(maintenant, instant), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.warn("Planification du réveil des créneaux impossible (le tick complet prendra le relais)", e);
        }
    }

    private void reveiller(Action action, Instant creneau) {
        try {
            // à l'heure du créneau, un créneau resté bloqué (cycle précédent actif) se réévalue : passage complet
            boolean complet = action == Action.CREATION || triggerScheduler.creneauxBloques();
            ReveilMoteur.Resultat resultat = complet ? engine.tickCreneaux() : engine.essayerAvancement();
            if (resultat == ReveilMoteur.Resultat.OCCUPE) {
                synchronized (this) {
                    if (!planificateur.isShutdown()) {
                        prevu = planificateur.schedule(() -> reveiller(action, creneau), REESSAI_MS, TimeUnit.MILLISECONDS);
                    }
                }
                return;
            }
            if (action == Action.CREATION) {
                synchronized (this) {
                    creneauTente = creneau;
                }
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
