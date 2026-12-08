package com.homelab.guetteur.secours;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Demande un Redis : -Dtest.redis.url=redis://127.0.0.1:6379/15 */
class VerrouTest {

    private final String url = System.getProperty("test.redis.url");
    private final String cle = "test:chef:" + UUID.randomUUID();

    @BeforeEach
    void redisRequis() {
        assumeTrue(url != null, "-Dtest.redis.url");
    }

    private Verrou verrou(int millisecondes) {
        return new Verrou(url, cle, Duration.ofMillis(millisecondes));
    }

    @Test
    void unSeulPorteurEtLeSecoursPrendLaSuiteALArret() throws Exception {
        try (var secours = verrou(5_000)) {
            try (var actif = verrou(5_000)) {
                assertTrue(actif.prendre());
                assertFalse(secours.prendre());
                assertTrue(actif.renouveler());
            }
            assertTrue(secours.prendre(), "rendu à l'arrêt, sans attendre l'expiration");
        }
    }

    @Test
    void sansRenouvellementLeVerrouExpireEtLAncienLApprend() throws Exception {
        try (var actif = verrou(300); var secours = verrou(5_000)) {
            assertTrue(actif.prendre());
            Thread.sleep(600);
            assertTrue(secours.prendre());
            assertFalse(actif.renouveler());
            var perdu = new CountDownLatch(1);
            actif.garder(perdu::countDown);
            assertTrue(perdu.await(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void leVerrouGardeNExpirePas() throws Exception {
        try (var actif = verrou(600); var secours = verrou(600)) {
            actif.attendre();
            actif.garder(() -> {
                throw new AssertionError("perdu");
            });
            Thread.sleep(1_500);
            assertFalse(secours.prendre());
        }
    }
}
