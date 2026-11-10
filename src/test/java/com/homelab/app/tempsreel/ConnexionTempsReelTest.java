package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Poignée de main, HELLO, ping/pong et messages invalides, avec un vrai client WebSocket sur un vrai port.
 * Les deux préfixes du projet ({@code /api/v1} et {@code /api}) sont servis.
 */
class ConnexionTempsReelTest extends AbstractTempsReelTest {

    @Autowired
    ConcentrateurSessions sessions;

    String url(String prefixe) {
        return "ws://localhost:" + port + prefixe + "/ws/events";
    }

    @Test
    void helloSurLePrefixeV1() throws Exception {
        ClientWs client = ClientWs.connecter(url("/api/v1"));
        try {
            JsonNode hello = client.suivante(5000);
            assertThat(hello).isNotNull();
            assertThat(hello.get("type").asText()).isEqualTo("HELLO");
            // serverTime : un instant ISO-8601 proche de maintenant
            Instant serveur = Instant.parse(hello.get("serverTime").asText());
            assertThat(serveur).isBetween(Instant.now().minusSeconds(30), Instant.now().plusSeconds(30));
            assertThat(hello.size()).as("aucun champ hors contrat").isEqualTo(2);
        } finally {
            client.fermer();
        }
    }

    @Test
    void helloSurLePrefixeSansVersion() throws Exception {
        ClientWs client = ClientWs.connecter(url("/api"));
        try {
            JsonNode hello = client.suivante(5000);
            assertThat(hello.get("type").asText()).isEqualTo("HELLO");
        } finally {
            client.fermer();
        }
    }

    @Test
    void pingRenvoiePong() throws Exception {
        ClientWs client = ClientWs.connecter(url("/api/v1"));
        try {
            client.suivante(5000); // HELLO
            client.envoyer("{\"action\":\"ping\"}");
            JsonNode pong = client.suivante(5000);
            assertThat(pong).isNotNull();
            assertThat(pong.toString()).isEqualTo("{\"type\":\"PONG\"}");
        } finally {
            client.fermer();
        }
    }

    @Test
    void messagesInvalidesSontIgnoresEtLaSessionSurvit() throws Exception {
        ClientWs client = ClientWs.connecter(url("/api/v1"));
        try {
            client.suivante(5000); // HELLO
            client.envoyer("pas du json");
            client.envoyer("{\"action\":\"inconnue\"}");
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":\"x\"}");
            client.envoyer("[1,2,3]");
            client.envoyer("{\"action\":\"ping\"}");
            JsonNode pong = client.suivante(5000);
            assertThat(pong.get("type").asText()).isEqualTo("PONG");
            assertThat(client.videLaFile()).isEmpty();
        } finally {
            client.fermer();
        }
    }

    @Test
    void lesSessionsSontComptees() throws Exception {
        int avant = sessions.nombre();
        ClientWs a = ClientWs.connecter(url("/api/v1"));
        ClientWs b = ClientWs.connecter(url("/api"));
        a.suivante(5000);
        b.suivante(5000);
        assertThat(sessions.nombre()).isEqualTo(avant + 2);
        a.fermer();
        b.fermer();
        long fin = System.currentTimeMillis() + 5000;
        while (sessions.nombre() > avant && System.currentTimeMillis() < fin) {
            Thread.sleep(20);
        }
        assertThat(sessions.nombre()).isEqualTo(avant);
    }

    @Test
    void uneRequeteHttpOrdinaireSurLaRouteNEstPasUnWebSocket() {
        var reponse = RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).build()
                .get().uri("http://localhost:" + port + "/api/v1/ws/events")
                .exchange((req, res) -> res.getStatusCode().value());
        assertThat(reponse).isBetween(400, 499);
    }
}
