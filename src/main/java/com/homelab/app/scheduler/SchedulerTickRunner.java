package com.homelab.app.scheduler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reader planifié : un tick toutes les N ms (30 s par défaut). */
@Component
public class SchedulerTickRunner {

    private static final Logger log = LoggerFactory.getLogger(SchedulerTickRunner.class);

    private final Engine engine;
    private final SchedulerProperties properties;
    private final SchedulerMetrics metrics;

    @org.springframework.beans.factory.annotation.Autowired
    public SchedulerTickRunner(Engine engine, SchedulerProperties properties, SchedulerMetrics metrics) {
        this(engine, properties, metrics, System::nanoTime);
    }

    /** Horloge monotone fournie (tests). */
    public SchedulerTickRunner(Engine engine, SchedulerProperties properties, SchedulerMetrics metrics,
                               java.util.function.LongSupplier nanoTime) {
        this.engine = engine;
        this.properties = properties;
        this.metrics = metrics;
        this.nanoTime = nanoTime;
    }

    private final java.util.function.LongSupplier nanoTime;

    /** Réveil à l'heure des créneaux (absent si désactivé) : reprogrammé après chaque tick complet. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReveilCreneaux reveilCreneaux;

    /** Instant (nanosecondes) du dernier tick complet ; 0 : aucun encore. */
    private long dernierComplet;

    /**
     * Passe toutes les {@code scheduler.tick-fast-ms} (2 s) : tick complet quand {@code scheduler.tick-ms} (30 s)
     * est écoulé, sinon tick rapide (avancement seul) tant qu'une production est active. Au repos, le moteur ne
     * fait donc rien de plus qu'avant.
     */
    @Scheduled(fixedDelayString = "${scheduler.tick-fast-ms:2000}", initialDelay = 5000)
    public void tickScheduled() {
        if (!properties.isEnabled()) {
            return;
        }
        long maintenant = nanoTime.getAsLong();
        boolean complet = dernierComplet == 0
                || (maintenant - dernierComplet) / 1_000_000 >= properties.getTickMs();
        try {
            if (complet) {
                // l'intervalle se mesure de DÉBUT de tick à DÉBUT de tick : poser l'instant après le tick ajouterait sa
                // durée à chaque période (dérive de 30 s + durée du tick)
                // posé au DÉBUT (pas de dérive) mais seulement si le tick a tourné : un tick complet qui n'a pas obtenu
                // le verrou est retenté au passage suivant au lieu d'attendre tick-ms de plus (#141)
                if (engine.tick()) {
                    dernierComplet = maintenant;
                    if (reveilCreneaux != null) {
                        reveilCreneaux.planifier();
                    }
                }
            } else if (properties.getTickFastMs() < properties.getTickMs()) {
                engine.tickRapide();
            }
        } finally {
            metrics.tickDone();
        }
    }
}
