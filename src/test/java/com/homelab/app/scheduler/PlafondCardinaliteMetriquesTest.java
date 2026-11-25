package com.homelab.app.scheduler;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PlafondCardinaliteMetriquesTest {

    @Test
    void auDelaDuPlafondLesChainesSontRegroupeesSousAutres() {
        MeterRegistry registre = new SimpleMeterRegistry();
        registre.config().meterFilter(PlafondCardinaliteMetriques.filtre(2));
        for (String c : new String[]{"a", "b", "c", "d", "a", "c"}) {
            registre.counter("scheduler_test_total", "chaine", c, "type", "SHELL").increment();
        }
        registre.counter("autre_metrique_total", "chaine", "z").increment();

        assertThat(registre.find("scheduler_test_total").counters()).hasSize(3);
        assertThat(registre.get("scheduler_test_total").tag("chaine", "a").counter().count()).isEqualTo(2);
        assertThat(registre.get("scheduler_test_total").tag("chaine", "autres").counter().count()).isEqualTo(3);
        assertThat(registre.get("autre_metrique_total").tag("chaine", "z").counter().count()).isEqualTo(1);
    }
}
