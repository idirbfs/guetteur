package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.Application;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link FanOutTempsReelTest} en mode moteur redis : deux répliques réelles (deux contextes, une base H2 et UN Redis
 * partagés). Les indices de runs et de productions viennent du stream {@code app0000:evenements}, lu par chaque réplique
 * pour ses propres navigateurs ; les indices de conception passent par le relais Pub/Sub ; l'outbox, pourtant activée,
 * n'est ni écrite ni lue. Exige {@code -Dtest.redis.url=redis://hote:port/base} (la base visée est VIDÉE).
 */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class FanOutTempsReelRedisTest extends AbstractTempsReelTest {

    private static final String URL = System.getProperty("test.redis.url");
    private static ConfigurableApplicationContext repliqueB;
    private static int portB;
    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;

    @Autowired JdbcTemplate jdbc;

    private static String[] reglages() {
        RedisURI uri = RedisURI.create(URL);
        return new String[]{"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=redis",
                "scheduler.moteur.redis-hote=" + uri.getHost(), "scheduler.moteur.redis-port=" + uri.getPort(),
                "scheduler.moteur.redis-base=" + uri.getDatabase(), "scheduler.moteur.wait-replicas=0",
                "scheduler.realtime.relais=redis", "scheduler.realtime.redis-hote=" + uri.getHost(),
                "scheduler.realtime.redis-port=" + uri.getPort(), "scheduler.realtime.redis-base=" + uri.getDatabase(),
                "scheduler.realtime.redis-canal=app0000:temps-reel:test-lot11",
                "scheduler.realtime.outbox-enabled=true", "scheduler.realtime.outbox-poll-ms=50",
                "scheduler.realtime.flux-ms=20"};
    }

    @DynamicPropertySource
    static void proprietes(DynamicPropertyRegistry registre) {
        if (URL == null || URL.isBlank()) {
            return;
        }
        for (String r : reglages()) {
            int i = r.indexOf('=');
            String valeur = r.substring(i + 1);
            registre.add(r.substring(0, i), () -> valeur);
        }
    }

    @BeforeAll
    static void demarrerLaSecondeReplique(@Autowired Environment environnementA) {
        client = RedisClient.create(URL);
        connexionTest = client.connect();
        connexionTest.sync().flushdb();
        String[] r = reglages();
        String[] args = new String[r.length + 3];
        args[0] = "--server.port=0";
        args[1] = "--spring.main.banner-mode=off";
        args[2] = "--spring.datasource.url=" + environnementA.getProperty("spring.datasource.url");
        for (int i = 0; i < r.length; i++) {
            args[i + 3] = "--" + r[i];
        }
        repliqueB = new SpringApplicationBuilder(Application.class).run(args);
        portB = Integer.parseInt(repliqueB.getEnvironment().getProperty("local.server.port"));
    }

    @AfterAll
    static void arreter() {
        if (repliqueB != null) {
            repliqueB.close();
        }
        if (connexionTest != null) {
            connexionTest.close();
            client.shutdown();
        }
    }

    private ClientWs connecterB() throws Exception {
        ClientWs c = ClientWs.connecter("ws://localhost:" + portB + "/api/v1/ws/events");
        assertThat(c.suivante(5000).get("type").asText()).isEqualTo("HELLO");
        return c;
    }

    private void ecrireDansLeFlux(Map<String, String> champs) {
        connexionTest.sync().xadd("app0000:evenements", champs);
    }

    private int lignesOutbox() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM realtime_event", Integer.class);
    }

    @Test
    void unRunDuFluxArriveUneSeuleFoisAChaqueRepliqueEtLOutboxResteVide() throws Exception {
        ClientWs surA = connecter();
        ClientWs surB = connecterB();
        try {
            Thread.sleep(300); // chaque relais de flux pose son curseur sur la fin
            int avant = lignesOutbox();
            long chaine = idUnique();
            ecrireDansLeFlux(Map.of("production", "5", "run", "6", "statut", "RUNNING",
                    "chaine", String.valueOf(chaine), "env", "APP"));
            for (ClientWs c : List.of(surA, surB)) {
                JsonNode trame = c.suivante(5000);
                assertThat(trame).isNotNull();
                assertThat(trame.get("type").asText()).isEqualTo("RUN_UPDATED");
                assertThat(trame.get("chainId").asLong()).isEqualTo(chaine);
                assertThat(trame.get("runId").asLong()).isEqualTo(6);
                assertThat(trame.get("status").asText()).isEqualTo("RUNNING");
            }
            Thread.sleep(300);
            assertThat(surA.suivante(300)).as("pas de doublon sur A").isNull();
            assertThat(surB.suivante(300)).as("pas de doublon sur B").isNull();
            assertThat(lignesOutbox()).isEqualTo(avant);
        } finally {
            surA.fermer();
            surB.fermer();
        }
    }

    @Test
    void unEvenementDeProductionArriveAuxDeuxRepliques() throws Exception {
        ClientWs surA = connecter();
        ClientWs surB = connecterB();
        try {
            Thread.sleep(300);
            long chaine = idUnique();
            ecrireDansLeFlux(Map.of("production", "5", "statut", "DONE_OK", "chaine", String.valueOf(chaine),
                    "env", "APP"));
            for (ClientWs c : List.of(surA, surB)) {
                JsonNode trame = c.suivante(5000);
                assertThat(trame.get("type").asText()).isEqualTo("PRODUCTION_UPDATED");
                assertThat(trame.get("chainId").asLong()).isEqualTo(chaine);
            }
        } finally {
            surA.fermer();
            surB.fermer();
        }
    }

    @Test
    void unIndiceDeConceptionEmisSurAArriveAuNavigateurDeBParLeRelaisRedis() throws Exception {
        ClientWs surA = connecter();
        ClientWs surB = connecterB();
        try {
            int avant = lignesOutbox();
            long chaine = idUnique();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(chaine, "APP")));
            assertThat(surA.suivante(5000).get("chainId").asLong()).isEqualTo(chaine);
            JsonNode distant = surB.suivante(5000);
            assertThat(distant).as("autre réplique, par Pub/Sub").isNotNull();
            assertThat(distant.get("chainId").asLong()).isEqualTo(chaine);
            Thread.sleep(300);
            assertThat(surB.suivante(300)).as("une seule fois").isNull();
            assertThat(lignesOutbox()).isEqualTo(avant);
        } finally {
            surA.fermer();
            surB.fermer();
        }
    }

    @Test
    void lAbonnementSAppliqueAuxEvenementsDuFlux() throws Exception {
        ClientWs surB = connecterB();
        try {
            long voulue = idUnique();
            long ignoree = idUnique();
            surB.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + voulue + "]}");
            surB.envoyer("{\"action\":\"ping\"}");
            surB.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);
            Thread.sleep(300);
            ecrireDansLeFlux(Map.of("production", "5", "run", "6", "statut", "RUNNING",
                    "chaine", String.valueOf(ignoree), "env", "APP"));
            ecrireDansLeFlux(Map.of("production", "5", "run", "7", "statut", "RUNNING",
                    "chaine", String.valueOf(voulue), "env", "APP"));
            assertThat(surB.suivante(5000).get("chainId").asLong()).isEqualTo(voulue);
            assertThat(surB.suivante(500)).as("la chaîne non abonnée est filtrée").isNull();
        } finally {
            surB.fermer();
        }
    }
}
