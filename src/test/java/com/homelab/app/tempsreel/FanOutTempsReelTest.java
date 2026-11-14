package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.Application;
import com.homelab.app.scheduler.LeaseService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deux répliques réelles (deux contextes Spring complets, deux serveurs, une base partagée) : un événement émis sur
 * l'une arrive aux navigateurs connectés à l'autre, une seule fois, et inversement. Seule la réplique qui détient le
 * lease fait avancer les runs, mais n'importe laquelle peut recevoir une action opérateur ou un navigateur.
 */
@TestPropertySource(properties = {"scheduler.realtime.outbox-enabled=true", "scheduler.realtime.outbox-poll-ms=100"})
class FanOutTempsReelTest extends AbstractTempsReelTest {

    private static ConfigurableApplicationContext repliqueB;
    private static int portB;

    @Autowired ApplicationContext repliqueA;

    @BeforeAll
    static void demarrerLaSecondeReplique(@Autowired Environment environnementA) {
        // arguments de ligne de commande : seuls à l'emporter sur application.properties (outbox désactivée en test)
        repliqueB = new SpringApplicationBuilder(Application.class).run("--server.port=0",
                "--scheduler.realtime.outbox-enabled=true", "--scheduler.realtime.outbox-poll-ms=100",
                "--spring.main.banner-mode=off",
                "--spring.datasource.url=" + environnementA.getProperty("spring.datasource.url"));
        portB = Integer.parseInt(repliqueB.getEnvironment().getProperty("local.server.port"));
    }

    @AfterAll
    static void arreterLaSecondeReplique() {
        if (repliqueB != null) {
            repliqueB.close();
        }
    }

    private ClientWs connecterB() throws Exception {
        ClientWs client = ClientWs.connecter("ws://localhost:" + portB + "/api/v1/ws/events");
        assertThat(client.suivante(5000).get("type").asText()).isEqualTo("HELLO");
        return client;
    }

    private void emettreSurB(long chaine) {
        PublicateurTempsReel publicateurB = repliqueB.getBean(PublicateurTempsReel.class);
        PlatformTransactionManager tmB = repliqueB.getBean(PlatformTransactionManager.class);
        new TransactionTemplate(tmB).executeWithoutResult(s ->
                publicateurB.publier(EvenementTempsReel.chaine(chaine, "APP")));
    }

    private static List<Long> chaines(List<JsonNode> trames) {
        return trames.stream().map(t -> t.get("chainId").asLong()).toList();
    }

    @Test
    void lesDeuxRepliquesSontDeuxInstancesDistinctes() {
        assertThat(repliqueB.getBean(RelaisOutbox.class).instance())
                .isNotEqualTo(repliqueA.getBean(RelaisOutbox.class).instance());
    }

    /** L'origine de l'outbox est l'identifiant d'instance du lease, celui écrit dans {@code agent.replique_connectee}. */
    @Test
    void lOrigineDeLOutboxEstLIdentifiantDInstanceDeLaReplique() {
        for (var replique : List.of(repliqueA, repliqueB)) {
            assertThat(replique.getBean(RelaisOutbox.class).instance())
                    .isEqualTo(replique.getBean(LeaseService.class).instanceId());
        }
    }

    @Test
    void unEvenementEmisSurAArriveAuNavigateurConnecteAB_UneSeuleFois() throws Exception {
        ClientWs surA = connecter();
        ClientWs surB = connecterB();
        try {
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));

            assertThat(surA.suivante(5000).get("chainId").asLong()).as("réplique émettrice").isEqualTo(chaine);
            JsonNode distant = surB.suivante(5000);
            assertThat(distant).as("autre réplique, via l'outbox").isNotNull();
            assertThat(distant.get("chainId").asLong()).isEqualTo(chaine);
            assertThat(distant.get("type").asText()).isEqualTo("CHAIN_UPDATED");

            // pas de doublon : une sentinelle émise ensuite arrive après un seul exemplaire de l'événement
            long sentinelle = emettreSentinelle();
            assertThat(chaines(jusquALaSentinelle(surA, sentinelle))).isEmpty();
            assertThat(chaines(jusquALaSentinelle(surB, sentinelle))).as("pas de doublon sur B").isEmpty();
        } finally {
            surA.fermer();
            surB.fermer();
        }
    }

    @Test
    void unEvenementEmisSurBArriveAuNavigateurConnecteAA_UneSeuleFois() throws Exception {
        ClientWs surA = connecter();
        ClientWs surB = connecterB();
        try {
            long chaine = idUnique();
            emettreSurB(chaine);

            assertThat(surB.suivante(5000).get("chainId").asLong()).as("réplique émettrice").isEqualTo(chaine);
            JsonNode distant = surA.suivante(5000);
            assertThat(distant).as("autre réplique, via l'outbox").isNotNull();
            assertThat(distant.get("chainId").asLong()).isEqualTo(chaine);

            long sentinelle = emettreSentinelle();
            assertThat(chaines(jusquALaSentinelle(surA, sentinelle))).as("pas de doublon sur A").isEmpty();
        } finally {
            surA.fermer();
            surB.fermer();
        }
    }

    @Test
    void lAbonnementEtLAclSAppliquentAussiAuxEvenementsVenusDeLAutreReplique() throws Exception {
        ClientWs surB = connecterB();
        try {
            long voulue = idUnique();
            long ignoree = idUnique();
            surB.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + voulue + "]}");
            surB.envoyer("{\"action\":\"ping\"}");
            surB.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);

            dansUneTransaction(() -> {
                publicateur.publier(EvenementTempsReel.chaine(ignoree, "APP"));
                publicateur.publier(EvenementTempsReel.chaine(voulue, "APP"));
            });
            JsonNode recue = surB.suivante(5000);
            assertThat(recue.get("chainId").asLong()).isEqualTo(voulue);
            assertThat(surB.suivante(500)).as("la chaîne non abonnée est filtrée").isNull();
        } finally {
            surB.fermer();
        }
    }
}
