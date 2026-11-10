package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.fail;

/**
 * Base des tests du canal temps réel : vrai serveur sur un port libre, vrais clients WebSocket. Toutes les classes
 * dérivées partagent le même contexte Spring (même configuration), donc le même serveur.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class AbstractTempsReelTest {

    /** Identifiants de chaîne fictifs, uniques dans la JVM : un client ne confond pas les événements de deux tests. */
    private static final AtomicLong IDS = new AtomicLong(700_000);

    @LocalServerPort
    protected int port;

    @Autowired
    protected PublicateurTempsReel publicateur;

    @Autowired
    protected PlatformTransactionManager transactions;

    protected static long idUnique() {
        return IDS.incrementAndGet();
    }

    protected String url() {
        return "ws://localhost:" + port + "/api/v1/ws/events";
    }

    /** Connecte un client et consomme son HELLO. */
    protected ClientWs connecter() throws Exception {
        ClientWs client = ClientWs.connecter(url());
        JsonNode hello = client.suivante(5000);
        if (hello == null || !"HELLO".equals(hello.get("type").asText())) {
            fail("HELLO attendu, reçu : " + hello);
        }
        return client;
    }

    /** Exécute l'action dans une transaction validée : les événements émis partent après le commit. */
    protected void dansUneTransaction(Runnable action) {
        new TransactionTemplate(transactions).executeWithoutResult(status -> action.run());
    }

    /** Émet un CHAIN_UPDATED de contrôle (après commit) pour borner une lecture sans attente à l'aveugle. */
    protected long emettreSentinelle() {
        long id = idUnique();
        dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(id, "SENTINELLE")));
        return id;
    }

    /**
     * Lit les trames jusqu'à la sentinelle (les événements sont ordonnés par réplique) et renvoie celles qui l'ont
     * précédée. Échoue si la sentinelle n'arrive pas.
     */
    protected List<JsonNode> jusquALaSentinelle(ClientWs client, long sentinelle) throws Exception {
        List<JsonNode> avant = new ArrayList<>();
        long fin = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < fin) {
            JsonNode trame = client.suivante(500);
            if (trame == null) {
                continue;
            }
            if (trame.has("chainId") && trame.get("chainId").asLong() == sentinelle) {
                return avant;
            }
            avant.add(trame);
        }
        fail("la sentinelle %d n'est pas arrivée (reçu avant : %s)", sentinelle, avant);
        return avant;
    }
}
