package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.memoire.MagasinMemoire;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link EmissionTempsReelTest} rejoué en mode moteur redis (magasin mémoire, outbox hors service) : le contrat de trame,
 * les abonnements et l'émission après commit sont inchangés ; en plus, les indices de runs et de productions viennent du
 * stream des événements, contexte compris.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire", "scheduler.realtime.flux-ms=20"})
class EmissionTempsReelRedisTest extends EmissionTempsReelTest {

    @Autowired MagasinMemoire magasin;

    @Test
    void unRunDuFluxArriveAuClientAuContratEtSansEnvironnement() throws Exception {
        ClientWs client = connecter();
        try {
            Thread.sleep(150); // le relais du flux pose son curseur sur la fin
            long chaine = idUnique();
            magasin.injecterEvenement(new Evenement("x", 5, 6, RunStatus.RUNNING, chaine, "APP"));
            String brut = client.recus.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(brut).matches("\\{\"type\":\"RUN_UPDATED\",\"chainId\":" + chaine
                    + ",\"productionId\":5,\"runId\":6,\"status\":\"RUNNING\",\"ts\":\"[^\"]+\"\\}");
            assertThat(brut).doesNotContain("APP");
        } finally {
            client.fermer();
        }
    }

    @Test
    void abonnementEtOrdreSAppliquentAuxEvenementsDuFlux() throws Exception {
        ClientWs client = connecter();
        try {
            long voulue = idUnique();
            long autre = idUnique();
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + voulue + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);
            Thread.sleep(150);
            magasin.injecterEvenement(new Evenement("x", 5, 6, RunStatus.RUNNING, autre, "APP"));
            magasin.injecterEvenement(new Evenement("x", 5, 6, RunStatus.DONE_OK, voulue, "APP"));
            magasin.injecterEvenement(new Evenement("x", 5, 0, RunStatus.DONE_OK, voulue, "APP"));
            JsonNode run = client.suivante(5000);
            JsonNode production = client.suivante(5000);
            assertThat(run.get("type").asText()).isEqualTo("RUN_UPDATED");
            assertThat(run.get("status").asText()).isEqualTo("DONE_OK");
            assertThat(production.get("type").asText()).isEqualTo("PRODUCTION_UPDATED");
            assertThat(production.get("runId").isNull()).isTrue();
            assertThat(client.suivante(500)).as("la chaîne non abonnée est filtrée").isNull();
        } finally {
            client.fermer();
        }
    }
}
