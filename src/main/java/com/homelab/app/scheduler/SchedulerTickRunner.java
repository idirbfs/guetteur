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

    public SchedulerTickRunner(Engine engine, SchedulerProperties properties, SchedulerMetrics metrics) {
        this.engine = engine;
        this.properties = properties;
        this.metrics = metrics;
    }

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
        long maintenant = System.nanoTime();
        boolean complet = dernierComplet == 0
                || (maintenant - dernierComplet) / 1_000_000 >= properties.getTickMs();
        try {
            if (complet) {
                engine.tick();
                dernierComplet = System.nanoTime();
            } else if (properties.getTickFastMs() < properties.getTickMs()) {
                engine.tickRapide();
            }
        } finally {
            metrics.tickDone();
        }
    }
}
