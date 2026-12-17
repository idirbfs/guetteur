package com.homelab.guetteur.repartition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Demande un Redis : -Dtest.redis.url=redis://127.0.0.1:6379/15 */
class RegistreRedisTest {

    private final String url = System.getProperty("test.redis.url");
    private final String prefixe = "test:repartition:" + UUID.randomUUID();

    @BeforeEach
    void redisRequis() {
        assumeTrue(url != null, "-Dtest.redis.url");
    }

    @Test
    void presenceChefEtAffectationPasseEntreDeuxPods() throws Exception {
        try (var a = new RegistreRedis(url, prefixe, Duration.ofSeconds(5));
                var b = new RegistreRedis(url, prefixe, Duration.ofSeconds(5))) {
            assertEquals(List.of(), a.vivants());
            a.annoncer(0);
            b.annoncer(2);
            assertEquals(List.of(0, 2), b.vivants());

            assertTrue(a.chef());
            assertFalse(b.chef());
            assertTrue(a.chef(), "le chef renouvelle son mandat");

            assertEquals(0, b.generation());
            assertTrue(b.lire().isEmpty());
            var affectation = new Affectation(3, 1_000, List.of(0, 2), Map.of("h1", 0, "h2", 2));
            a.publier(affectation);
            assertEquals(3, b.generation());
            assertEquals(affectation, b.lire().orElseThrow());
        }
    }

    @Test
    void sansBattementLaPresenceExpire() throws Exception {
        try (var a = new RegistreRedis(url, prefixe, Duration.ofMillis(300))) {
            a.annoncer(1);
            assertEquals(List.of(1), a.vivants());
            Thread.sleep(500);
            assertEquals(List.of(), a.vivants());
        }
    }

    @Test
    void lePodSuivantPrendLeMandatQuandLeChefSEteint() throws Exception {
        try (var b = new RegistreRedis(url, prefixe, Duration.ofSeconds(5))) {
            try (var a = new RegistreRedis(url, prefixe, Duration.ofSeconds(5))) {
                assertTrue(a.chef());
                assertFalse(b.chef());
            }
            assertTrue(b.chef(), "le verrou est rendu à la fermeture");
        }
    }
}
