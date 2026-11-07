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

    @Scheduled(fixedDelayString = "${scheduler.tick-ms:30000}", initialDelay = 5000)
    public void tickScheduled() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            engine.tick();
        } finally {
            metrics.tickDone();
        }
    }
}
