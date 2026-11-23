package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/** Mode moteur redis : l'outbox {@code realtime_event} n'est ni écrite, ni lue, même activée. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire",
        "scheduler.realtime.outbox-enabled=true", "scheduler.realtime.outbox-poll-ms=50"})
class OutboxAbsenteEnModeRedisTest extends AbstractTempsReelTest {

    @Autowired JdbcTemplate jdbc;

    private int lignes() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM realtime_event", Integer.class);
    }

    @Test
    void unIndiceNEcritAucuneLigneDansLOutbox() throws Exception {
        ClientWs client = connecter();
        try {
            int avant = lignes();
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));
            assertThat(client.suivante(5000).get("chainId").asLong()).as("diffusion locale").isEqualTo(chaine);
            Thread.sleep(300); // laisse le temps à une écriture d'outbox (thread de diffusion)
            assertThat(lignes()).isEqualTo(avant);
        } finally {
            client.fermer();
        }
    }

    @Test
    void uneLigneDeLOutboxNEstJamaisDiffusee() throws Exception {
        ClientWs client = connecter();
        try {
            Thread.sleep(300); // laisse la lecture de l'outbox (si elle tournait) poser son filigrane
            long etrangere = idUnique();
            jdbc.update("INSERT INTO realtime_event (origin, type, chain_id, status, created_at, environment_code)"
                            + " VALUES (?, 'CHAIN_UPDATED', ?, NULL, ?, 'APP')", "autre-replique", etrangere,
                    OffsetDateTime.now(ZoneOffset.UTC));
            Thread.sleep(300);
            long sentinelle = emettreSentinelle();
            assertThat(jusquALaSentinelle(client, sentinelle)).extracting(JsonNode::toString)
                    .noneMatch(t -> t.contains("\"chainId\":" + etrangere));
        } finally {
            client.fermer();
        }
    }

    @Test
    void sansRelaisRedisLesIndicesNonRelayesSontComptesCommePerdus() {
        double avant = pertesOutbox();
        dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(idUnique(), "APP")));
        long fin = System.currentTimeMillis() + 5000;
        while (pertesOutbox() <= avant && System.currentTimeMillis() < fin) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertThat(pertesOutbox()).isGreaterThan(avant);
    }

    @Autowired io.micrometer.core.instrument.MeterRegistry registre;

    private double pertesOutbox() {
        return registre.get("scheduler_realtime_events_lost_total").tag("raison", "outbox").counter().count();
    }
}
