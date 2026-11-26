package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.agent.AgentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Vue agent : dernière connexion concurrente refusée (date, hôte, récence de 900 s). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentVueConnexionConcurrenteTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @LocalServerPort int port;
    @Autowired AgentService service;
    @Autowired JdbcTemplate jdbc;

    private Long agent() {
        return service.creer("vue-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test")
                .agent().getId();
    }

    private JsonNode vue(Long id) {
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .messageConverters(c -> c.add(0, new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()))
                .baseUrl("http://localhost:" + port).build()
                .get().uri("/api/v1/agents/" + id).retrieve().body(JsonNode.class).get("agent");
    }

    private void refuse(Long id, long ilYaSecondes, String hote) {
        jdbc.update("update agent set connexion_refusee_le = ?, connexion_refusee_hote = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(ilYaSecondes)), hote, id);
    }

    @Test
    void uneVueSansRefusRendNullNullFalse() {
        JsonNode v = vue(agent());
        assertThat(v.get("connexionConcurrenteRefuseeLe").isNull()).isTrue();
        assertThat(v.get("connexionConcurrenteRefuseeHote").isNull()).isTrue();
        assertThat(v.get("connexionConcurrenteRecente").asBoolean()).isFalse();
    }

    @Test
    void uneVueApresRefusExposeLeHoteEtLaDate() {
        Long id = agent();
        refuse(id, 60, "ancien-pve");
        JsonNode v = vue(id);
        assertThat(v.get("connexionConcurrenteRefuseeHote").asText()).isEqualTo("ancien-pve");
        assertThat(Instant.parse(v.get("connexionConcurrenteRefuseeLe").asText()))
                .isBetween(Instant.now().minusSeconds(120), Instant.now());
        assertThat(v.get("connexionConcurrenteRecente").asBoolean()).isTrue();
    }

    @Test
    void unRefusDeMoinsDeQuinzeMinutesEstRecentAuDeLaPasIlNeLEstPlus() {
        Long id = agent();
        refuse(id, 14 * 60, "h");
        assertThat(vue(id).get("connexionConcurrenteRecente").asBoolean()).isTrue();
        refuse(id, 16 * 60, "h");
        JsonNode v = vue(id);
        assertThat(v.get("connexionConcurrenteRecente").asBoolean()).isFalse();
        assertThat(v.get("connexionConcurrenteRefuseeLe").isNull()).isFalse();
        assertThat(v.get("connexionConcurrenteRefuseeHote").asText()).isEqualTo("h");
    }

    @Test
    void lAncienneVueNeCasseRien() {
        JsonNode v = vue(agent());
        assertThat(v.has("version")).isTrue();
        assertThat(v.has("hote")).isTrue();
        assertThat(v.has("agentCapableMajSuperviseur")).isTrue();
        assertThat(v.has("enLigne")).isTrue();
    }
}
