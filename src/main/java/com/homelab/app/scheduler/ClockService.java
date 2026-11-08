package com.homelab.app.scheduler;

import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/** Point unique pour tout Instant/LocalDate/ZonedDateTime du moteur (Clock injecté, tests reproductibles). */
@Service
public class ClockService {

    private final Clock clock;
    private final SchedulerProperties properties;

    public ClockService(Clock clock, SchedulerProperties properties) {
        this.clock = clock;
        this.properties = properties;
    }

    public Instant now() {
        return Instant.now(clock);
    }

    public ZoneId zone() {
        return ZoneId.of(properties.getTimezone());
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(zone()));
    }

    public ZonedDateTime zonedNow() {
        return ZonedDateTime.now(clock.withZone(zone()));
    }
}
