package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Trame du contrat, abonnements, et émission strictement après le commit. */
class EmissionTempsReelTest extends AbstractTempsReelTest {

    @Test
    void laTrameRespecteLeContratChampPourChamp() throws Exception {
        ClientWs client = connecter();
        try {
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));

            String brut = client.recus.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(brut).isNotNull();
            // ordre et champs nuls du contrat
            assertThat(brut).matches("\\{\"type\":\"CHAIN_UPDATED\",\"chainId\":" + chaine
                    + ",\"productionId\":null,\"runId\":null,\"status\":null,\"ts\":\"[^\"]+\"\\}");
            JsonNode trame = new com.fasterxml.jackson.databind.ObjectMapper().readTree(brut);
            assertThat(Instant.parse(trame.get("ts").asText()))
                    .isBetween(Instant.now().minusSeconds(30), Instant.now().plusSeconds(30));
            assertThat(brut).doesNotContain("APP"); // le code d'application ne sort jamais
        } finally {
            client.fermer();
        }
    }

    @Test
    void sansAbonnementToutEstRecu() throws Exception {
        ClientWs client = connecter();
        try {
            long a = idUnique();
            long b = idUnique();
            dansUneTransaction(() -> {
                publicateur.publier(EvenementTempsReel.chaine(a, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(b, "APP"));
            });
            long sentinelle = emettreSentinelle();
            List<JsonNode> recus = jusquALaSentinelle(client, sentinelle);
            assertThat(recus).extracting(t -> t.get("chainId").asLong()).containsExactly(a, b);
        } finally {
            client.fermer();
        }
    }

    @Test
    void abonnementParChaineFiltre() throws Exception {
        ClientWs client = connecter();
        try {
            long a = idUnique();
            long b = idUnique();
            long sentinelle = idUnique();
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + a + "," + sentinelle + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            assertThat(client.suivante(5000).get("type").asText()).isEqualTo("PONG"); // abonnement pris en compte

            dansUneTransaction(() -> {
                publicateur.publier(EvenementTempsReel.chaine(b, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(a, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(b, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(sentinelle, "APP"));
            });
            List<JsonNode> recus = jusquALaSentinelle(client, sentinelle);
            assertThat(recus).extracting(t -> t.get("chainId").asLong()).containsExactly(a);
        } finally {
            client.fermer();
        }
    }

    @Test
    void subscribeRemplaceLAbonnementPrecedent() throws Exception {
        ClientWs client = connecter();
        try {
            long a = idUnique();
            long b = idUnique();
            long sentinelle = idUnique();
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + a + "]}");
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + b + "," + sentinelle + "]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.suivante(5000); // PONG

            dansUneTransaction(() -> {
                publicateur.publier(EvenementTempsReel.chaine(a, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(b, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(sentinelle, "APP"));
            });
            assertThat(jusquALaSentinelle(client, sentinelle)).extracting(t -> t.get("chainId").asLong())
                    .containsExactly(b);
        } finally {
            client.fermer();
        }
    }

    @Test
    void abonnementVideOuSansListeRevientAToutesLesChaines() throws Exception {
        ClientWs client = connecter();
        try {
            long a = idUnique();
            long b = idUnique();
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + a + "]}");
            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[]}");
            client.envoyer("{\"action\":\"ping\"}");
            client.suivante(5000); // PONG
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(b, "APP")));
            assertThat(jusquALaSentinelle(client, emettreSentinelle())).extracting(t -> t.get("chainId").asLong())
                    .containsExactly(b);

            client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + a + "]}");
            client.envoyer("{\"action\":\"subscribe\"}");
            client.envoyer("{\"action\":\"ping\"}");
            client.suivante(5000); // PONG
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(b, "APP")));
            assertThat(jusquALaSentinelle(client, emettreSentinelle())).extracting(t -> t.get("chainId").asLong())
                    .containsExactly(b);
        } finally {
            client.fermer();
        }
    }

    @Test
    void aucunEvenementAvantLeCommit() throws Exception {
        ClientWs client = connecter();
        try {
            long chaine = idUnique();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));
                try {
                    // la transaction est encore ouverte : rien ne doit être parti
                    assertThat(client.suivante(400)).isNull();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            JsonNode apres = client.suivante(5000);
            assertThat(apres).isNotNull();
            assertThat(apres.get("chainId").asLong()).isEqualTo(chaine);
        } finally {
            client.fermer();
        }
    }

    @Test
    void aucunEvenementSiLaTransactionEstAnnulee() throws Exception {
        ClientWs client = connecter();
        try {
            long chaine = idUnique();
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));
                status.setRollbackOnly();
            });
            try {
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));
                    throw new IllegalStateException("échec métier");
                });
            } catch (IllegalStateException attendue) {
                // annulée par l'exception
            }
            assertThat(jusquALaSentinelle(client, emettreSentinelle())).isEmpty();
        } finally {
            client.fermer();
        }
    }

    @Test
    void horsTransactionLEvenementPartImmediatement() throws Exception {
        ClientWs client = connecter();
        try {
            long chaine = idUnique();
            publicateur.publier(EvenementTempsReel.chaine(chaine, "APP"));
            JsonNode trame = client.suivante(5000);
            assertThat(trame.get("chainId").asLong()).isEqualTo(chaine);
        } finally {
            client.fermer();
        }
    }

    @Test
    void chaqueClientRecoitLEvenement() throws Exception {
        ClientWs un = connecter();
        ClientWs deux = connecter();
        try {
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));
            assertThat(un.suivante(5000).get("chainId").asLong()).isEqualTo(chaine);
            assertThat(deux.suivante(5000).get("chainId").asLong()).isEqualTo(chaine);
        } finally {
            un.fermer();
            deux.fermer();
        }
    }
}
