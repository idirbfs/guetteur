package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Chaque changement de conception d'une chaîne (publication ou écran hérité qui bumpe {@code chain.version}) est
 * annoncé par {@code CHAIN_UPDATED} une fois validé ; une publication refusée n'émet rien.
 */
class ConceptionTempsReelTest extends AbstractTempsReelTest {

    private RestClient rest() {
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .messageConverters(c -> c.add(0, new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()))
                .baseUrl("http://localhost:" + port + "/api/v1").build();
    }

    private long creer(String chemin, Map<String, ?> corps) {
        JsonNode reponse = rest().post().uri(chemin).body(corps).retrieve().body(JsonNode.class);
        return reponse.get("id").asLong();
    }

    private JsonNode chaineMiseAJour(ClientWs client, long chaine) throws Exception {
        return client.attendre(t -> "CHAIN_UPDATED".equals(t.get("type").asText())
                && t.get("chainId").asLong() == chaine, 10_000);
    }

    private long application() {
        String code = "CONC" + idUnique();
        return creer("/environments", Map.of("code", code));
    }

    @Test
    void creationRenommageEtSuppressionDUneChaine() throws Exception {
        long app = application();
        ClientWs client = connecter();
        try {
            long chaine = creer("/chains", Map.of("environmentId", app, "name", "c1"));
            JsonNode creation = chaineMiseAJour(client, chaine);
            assertThat(creation).as("création").isNotNull();
            assertThat(creation.get("productionId").isNull()).isTrue();
            assertThat(creation.get("runId").isNull()).isTrue();
            assertThat(creation.get("status").isNull()).isTrue();

            rest().put().uri("/chains/{id}", chaine).body(Map.of("environmentId", app, "name", "c2"))
                    .retrieve().toBodilessEntity();
            assertThat(chaineMiseAJour(client, chaine)).as("renommage").isNotNull();

            rest().delete().uri("/chains/{id}", chaine).retrieve().toBodilessEntity();
            assertThat(chaineMiseAJour(client, chaine)).as("suppression").isNotNull();
        } finally {
            client.fermer();
        }
    }

    @Test
    void lesEcransHeritesQuiBumpentLaVersionEmettent() throws Exception {
        long app = application();
        long chaine = creer("/chains", Map.of("environmentId", app, "name", "heritage"));
        long job = creer("/jobs", Map.of("chainId", chaine, "name", "j", "type", "SHELL", "taskPayload", "true"));
        ClientWs client = connecter();
        try {
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + chaine + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);

            creer("/chains/" + chaine + "/steps", Map.of("jobId", job, "name", "etape"));
            assertThat(chaineMiseAJour(client, chaine)).as("étape").isNotNull();

            creer("/triggers", Map.of("targetId", chaine, "scheduleType", "MANUAL"));
            assertThat(chaineMiseAJour(client, chaine)).as("déclencheur").isNotNull();

            creer("/variables", Map.of("scope", "CHAIN", "scopeId", chaine, "name", "V", "value", "x"));
            assertThat(chaineMiseAJour(client, chaine)).as("variable").isNotNull();

            rest().put().uri("/chains/{id}/alert-rule", chaine).body(Map.of("onFailure", true))
                    .retrieve().toBodilessEntity();
            assertThat(chaineMiseAJour(client, chaine)).as("règle d'alerte").isNotNull();
        } finally {
            client.fermer();
        }
    }

    @Test
    void laModificationDUnJobAnnonceLesChainesQuiLUtilisent() throws Exception {
        long app = application();
        long chaine = creer("/chains", Map.of("environmentId", app, "name", "utilisatrice"));
        long autre = creer("/chains", Map.of("environmentId", app, "name", "etrangere"));
        long job = creer("/jobs", Map.of("chainId", chaine, "name", "j", "type", "SHELL", "taskPayload", "true"));
        creer("/chains/" + chaine + "/steps", Map.of("jobId", job, "name", "etape"));
        ClientWs client = connecter();
        try {
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + chaine + "," + autre + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);
            long avant = rest().get().uri("/chains/{id}", chaine).retrieve().body(JsonNode.class).get("version").asLong();

            rest().put().uri("/jobs/{id}", job)
                    .body(Map.of("chainId", chaine, "name", "j2", "type", "SHELL", "taskPayload", "false"))
                    .retrieve().toBodilessEntity();

            assertThat(chaineMiseAJour(client, chaine)).as("chaîne utilisatrice").isNotNull();
            assertThat(client.videLaFile()).as("aucune trame pour la chaîne étrangère")
                    .noneMatch(t -> t.has("chainId") && t.get("chainId").asLong() == autre);
            long apres = rest().get().uri("/chains/{id}", chaine).retrieve().body(JsonNode.class).get("version").asLong();
            assertThat(apres).as("la version de la chaîne ne bouge pas").isEqualTo(avant);
        } finally {
            client.fermer();
        }
    }

    @Test
    void laPublicationDeConceptionEstAnnonceeApresSonCommit() throws Exception {
        long app = application();
        long chaine = creer("/chains", Map.of("environmentId", app, "name", "publiee"));
        ClientWs client = connecter();
        try {
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + chaine + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);

            JsonNode resultat = rest().put().uri("/chains/{id}/design", chaine)
                    .body(Map.of("version", 0, "steps", List.of(), "dependencies", List.of()))
                    .retrieve().body(JsonNode.class);
            assertThat(resultat.get("version").asLong()).isEqualTo(1);

            JsonNode trame = chaineMiseAJour(client, chaine);
            assertThat(trame).isNotNull();
            assertThat(trame.get("type").asText()).isEqualTo("CHAIN_UPDATED");
        } finally {
            client.fermer();
        }
    }

    @Test
    void unePublicationRefuseeNEmetRien() throws Exception {
        long app = application();
        ClientWs temoin = connecter();
        long chaine = creer("/chains", Map.of("environmentId", app, "name", "refusee"));
        assertThat(chaineMiseAJour(temoin, chaine)).as("création, déjà livrée avant de commencer").isNotNull();
        ClientWs client = connecter();
        try {
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + chaine + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);

            // version périmée : 409, la transaction (dont le CAS de version) est annulée
            assertThatThrownBy(() -> rest().put().uri("/chains/{id}/design", chaine)
                    .body(Map.of("version", 99, "steps", List.of(), "dependencies", List.of()))
                    .retrieve().toBodilessEntity())
                    .isInstanceOfSatisfying(HttpClientErrorException.class,
                            e -> assertThat(e.getStatusCode().value()).isEqualTo(409));

            long sentinelle = emettreSentinelle();
            assertThat(jusquALaSentinelle(temoin, sentinelle)).noneMatch(t -> t.get("chainId").asLong() == chaine);
            assertThat(client.videLaFile()).as("aucune trame pour la chaîne").isEmpty();
        } finally {
            client.fermer();
            temoin.fermer();
        }
    }
}
