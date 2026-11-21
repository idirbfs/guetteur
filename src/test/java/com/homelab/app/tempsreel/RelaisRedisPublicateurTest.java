package com.homelab.app.tempsreel;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mode {@code scheduler.realtime.relais=redis} (#152) dans le contexte complet : un lot d'indices part par le canal
 * Pub/Sub et n'écrit rien dans {@code realtime_event} ; canal indisponible : le lot part par l'outbox (repli).
 */
@SpringBootTest(properties = {"scheduler.realtime.relais=redis", "scheduler.realtime.redis-hote=localhost",
        "scheduler.realtime.outbox-enabled=true"})
class RelaisRedisPublicateurTest {

    @TestConfiguration
    static class CanalDeTest {
        @Bean
        @Primary
        RelaisRedisTest.CanalMemoire canalMemoire() {
            return new RelaisRedisTest.CanalMemoire();
        }
    }

    @Autowired PublicateurTempsReel publicateur;
    @Autowired RelaisRedisTest.CanalMemoire canal;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reinitialiser() {
        canal.connecte = true;
        canal.publies.clear();
    }

    private long lignesOutbox(long chaine) {
        return jdbc.queryForObject("select count(*) from realtime_event where chain_id = ?", Long.class, chaine);
    }

    @Test
    void unIndicePartParRedisSansEcrireDansLOutbox() {
        long chaine = 900_001L;
        publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));

        attendre(() -> canal.publies.stream().anyMatch(m -> m.contains("\"c\":" + chaine)));
        assertThat(lignesOutbox(chaine)).isZero();
    }

    @Test
    void sansRedisLIndicePartParLOutbox() {
        long chaine = 900_002L;
        canal.connecte = false;
        publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));

        attendre(() -> lignesOutbox(chaine) == 1);
        assertThat(canal.publies).noneMatch(m -> m.contains("\"c\":" + chaine));
    }

    private static void attendre(BooleanSupplier condition) {
        long fin = System.currentTimeMillis() + 10_000;
        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("condition attendue en 10 s").isLessThan(fin);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
