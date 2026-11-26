package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.SessionAgent;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.LeaseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Connexion WebSocket des agents (spec §7, §7.5) : authentification par jeton à la poignée de main, BONJOUR /
 * BIENVENUE / REFUS, session en base (réplique, identifiant de session, dernier contact), remplacement d'une connexion
 * par la suivante, battements, suspension poussée, jeton régénéré (ici ou sur une autre réplique), sessions muettes.
 * Vrai serveur sur un port libre, vrais clients ({@link FauxAgent}). Aucune attente fixe : chaque attente est un
 * sondage borné.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentConnexionTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);

    @LocalServerPort int port;
    @Autowired AgentService service;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired LeaseService lease;
    @Autowired JdbcTemplate jdbc;

    /** Agent créé pour le test, avec son jeton en clair. */
    private record Declare(Long id, String nom, String jeton) {
    }

    private Declare declarer(Integer runsMax) {
        String nom = "cnx-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = service.creer(nom, null, runsMax, "test");
        return new Declare(cree.agent().getId(), nom, cree.jeton());
    }

    private RestClient rest() {
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .messageConverters(c -> c.add(0, new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter()))
                .baseUrl("http://localhost:" + port).build();
    }

    private JsonNode vue(Long id) {
        return rest().get().uri("/api/v1/agents/" + id).retrieve().body(JsonNode.class).get("agent");
    }

    private Agent enBase(Long id) {
        return agents.findById(id).orElseThrow();
    }

    private static void sonder(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + DELAI.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) {
                fail("Condition non atteinte en " + DELAI + " : " + quoi);
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    // ------------------------------------------------------------------ poignée de main

    @Test
    void jetonInconnuRefuse401() throws Exception {
        String url = FauxAgent.url(port);
        assertThat(FauxAgent.refus(url, "jeton-qui-n-existe-pas")).isEqualTo(401);
        assertThat(FauxAgent.refus(url, null)).as("sans en-tête Authorization").isEqualTo(401);
        assertThat(FauxAgent.refus("ws://localhost:" + port + FauxAgent.CHEMIN_COURT, "inconnu")).isEqualTo(401);
        Declare d = declarer(null);
        assertThat(FauxAgent.refus(url, d.jeton())).as("jeton valide : poignée de main acceptée").isEqualTo(-1);
    }

    @Test
    void bonjourRecoitBienvenueEtLAgentPasseEnLigne() throws Exception {
        Declare d = declarer(4);
        assertThat(vue(d.id()).get("enLigne").asBoolean()).isFalse();
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            MessageAgent.Bienvenue bienvenue = agent.direBonjour(d.nom(), "1.2.3");
            assertThat(bienvenue).isEqualTo(new MessageAgent.Bienvenue(4, false, 10));

            JsonNode v = vue(d.id());
            assertThat(v.get("enLigne").asBoolean()).isTrue();
            assertThat(v.get("version").asText()).isEqualTo("1.2.3");
            assertThat(v.get("protocole").asInt()).isEqualTo(1);
            assertThat(v.get("hote").asText()).isEqualTo("hote-" + d.nom());
            assertThat(v.get("os").asText()).isEqualTo("Linux 6.1");
            assertThat(v.get("java").asText()).isEqualTo("21.0.5");
            assertThat(v.get("connecteDepuis").isNull()).isFalse();
            assertThat(v.toString()).doesNotContain(d.jeton()).doesNotContain("mpreinte");

            Agent a = enBase(d.id());
            assertThat(a.getRepliqueConnectee()).isEqualTo(lease.instanceId());
            assertThat(a.getSessionId()).isNotBlank();
            assertThat(a.getDernierContact()).isNotNull();
            assertThat(registre.estConnecteIci(d.id())).isTrue();
            assertThat(registre.agentsConnectesIci()).contains(d.id());
            assertThat(registre.session(d.id())).map(SessionAgent::agentId).contains(d.id());
            assertThat(registre.nombre()).isPositive();
        }
    }

    @Test
    void laRouteCourteEstAussiOuverte() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter("ws://localhost:" + port + FauxAgent.CHEMIN_COURT, d.jeton())) {
            assertThat(agent.direBonjour(d.nom(), "1.0.0").runsMax()).isEqualTo(10);
        }
    }

    @Test
    void protocoleIncompatibleRecoitRefus() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.envoyer(FauxAgent.bonjour(d.nom(), "3.0.0", 2));
            MessageAgent.Refus refus = agent.attendre(MessageAgent.Refus.class, DELAI);
            assertThat(refus.raison()).contains("2").contains("1");
            assertThat(agent.attendreFermeture(DELAI)).as("fermée après le REFUS").isTrue();
            assertThat(agent.recus()).noneMatch(m -> m instanceof MessageAgent.Bienvenue);
        }
        JsonNode v = vue(d.id());
        assertThat(v.get("etat").asText()).isEqualTo("INCOMPATIBLE");
        assertThat(v.get("version").asText()).isEqualTo("3.0.0");
        assertThat(v.get("protocole").asInt()).isEqualTo(2);
        assertThat(v.get("enLigne").asBoolean()).isFalse();
        assertThat(enBase(d.id()).getRepliqueConnectee()).isNull();
        assertThat(registre.estConnecteIci(d.id())).isFalse();
    }

    // ------------------------------------------------------------------ cycle de vie

    @Test
    void secondeConnexionRemplaceLaPremiere() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent premiere = FauxAgent.connecter(port, d.jeton())) {
            premiere.direBonjour(d.nom(), "1.0.0");
            SessionAgent sessionPremiere = registre.session(d.id()).orElseThrow();
            String idPremiere = enBase(d.id()).getSessionId();
            try (FauxAgent seconde = FauxAgent.connecter(port, d.jeton())) {
                seconde.direBonjour(d.nom(), "1.0.1");
                assertThat(premiere.attendreFermeture(DELAI)).as("la première connexion est fermée").isTrue();
                // la fermeture de la première est entièrement traitée côté serveur : elle n'a pas effacé la seconde
                sonder("fin de la première session", sessionPremiere::estTerminee);
                Agent a = enBase(d.id());
                assertThat(a.getSessionId()).isNotEqualTo(idPremiere);
                assertThat(a.getRepliqueConnectee()).isEqualTo(lease.instanceId());
                assertThat(a.getVersion()).isEqualTo("1.0.1");
                assertThat(registre.session(d.id())).get().isNotSameAs(sessionPremiere);
                assertThat(vue(d.id()).get("enLigne").asBoolean()).isTrue();
                assertThat(seconde.estOuvert()).isTrue();
            }
        }
    }

    @Test
    void deconnexionPasseHorsLigne() throws Exception {
        Declare d = declarer(null);
        FauxAgent agent = FauxAgent.connecter(port, d.jeton());
        agent.direBonjour(d.nom(), "1.0.0");
        assertThat(vue(d.id()).get("enLigne").asBoolean()).isTrue();
        agent.close();
        sonder("agent hors ligne après la déconnexion", () -> !vue(d.id()).get("enLigne").asBoolean());
        assertThat(enBase(d.id()).getRepliqueConnectee()).isNull();
        assertThat(registre.estConnecteIci(d.id())).isFalse();
        assertThat(registre.session(d.id())).isEmpty();
    }

    @Test
    void battementEcritLeDernierContact() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            Instant ancien = Instant.parse("2000-01-01T00:00:00Z");
            jdbc.update("update agent set dernier_contact = ? where id = ?", Timestamp.from(ancien), d.id());
            assertThat(vue(d.id()).get("enLigne").asBoolean()).isFalse();
            agent.battre(0);
            sonder("dernier contact rafraîchi par le battement",
                    () -> enBase(d.id()).getDernierContact().isAfter(Instant.parse("2001-01-01T00:00:00Z")));
            assertThat(vue(d.id()).get("enLigne").asBoolean()).isTrue();
            assertThat(agent.estOuvert()).isTrue();
        }
    }

    @Test
    void unMessageIllisibleNeFermePasLaSession() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            agent.envoyerBrut("pas du json");
            agent.envoyerBrut("{\"type\":\"FINI\",\"lancementId\":\"l-1\"}"); // FINI sans code
            agent.envoyerBrut("{\"type\":\"INCONNU\"}");
            agent.envoyer(new MessageAgent.Recu("l-inconnu")); // types pris en charge plus tard : ignorés
            jdbc.update("update agent set dernier_contact = ? where id = ?",
                    Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")), d.id());
            agent.battre(0); // traité après les précédents (ordre de la session) : la session a survécu
            sonder("battement traité après les messages illisibles",
                    () -> enBase(d.id()).getDernierContact().isAfter(Instant.parse("2001-01-01T00:00:00Z")));
            assertThat(agent.estOuvert()).isTrue();
        }
    }

    @Test
    void unBonjourVolumineuxEstAccepte() throws Exception {
        Declare d = declarer(null);
        String sortie = "x".repeat(24_000);
        List<MessageAgent.Fini> resultats = List.of(
                new MessageAgent.Fini("l-a", 0, Instant.now(), sortie, null),
                new MessageAgent.Fini("l-b", 1, Instant.now(), sortie, null),
                new MessageAgent.Fini("l-c", 2, Instant.now(), sortie, null));
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.envoyer(new MessageAgent.Bonjour(d.nom(), "1.0.0", 1, null, null, null, null, List.of(), resultats));
            assertThat(agent.attendre(MessageAgent.Bienvenue.class, DELAI).battementSecondes()).isEqualTo(10);
        }
    }

    @Test
    void lesMessagesAvantLeBonjourSontIgnores() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.battre(0);
            assertThat(agent.direBonjour(d.nom(), "1.0.0")).isNotNull();
            assertThat(registre.estConnecteIci(d.id())).isTrue();
        }
    }

    @Test
    void envoyerVersUnAgentConnecte() throws Exception {
        Declare d = declarer(null);
        assertThat(registre.envoyer(d.id(), new MessageAgent.Acquitte("l-1"))).as("pas de session").isFalse();
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            assertThat(registre.envoyer(d.id(), new MessageAgent.Acquitte("l-0")))
                    .as("session ouverte mais pas encore accueillie").isFalse();
            agent.direBonjour(d.nom(), "1.0.0");
            assertThat(registre.envoyer(d.id(), new MessageAgent.Acquitte("l-2"))).isTrue();
            assertThat(agent.attendre(MessageAgent.Acquitte.class, DELAI).lancementId()).isEqualTo("l-2");
        }
    }

    // ------------------------------------------------------------------ événements et révocation

    @Test
    void suspensionPousseeALAgentConnecte() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            assertThat(agent.direBonjour(d.nom(), "1.0.0").suspendu()).isFalse();
            rest().post().uri("/api/v1/agents/" + d.id() + "/suspendre").retrieve().toBodilessEntity();
            assertThat(agent.attendre(MessageAgent.Suspension.class, DELAI).suspendu()).isTrue();
            rest().post().uri("/api/v1/agents/" + d.id() + "/reprendre").retrieve().toBodilessEntity();
            assertThat(agent.attendre(MessageAgent.Suspension.class, DELAI).suspendu()).isFalse();
            assertThat(agent.estOuvert()).isTrue();
        }
    }

    @Test
    void unAgentSuspenduLeSaitDesLeBienvenue() throws Exception {
        Declare d = declarer(null);
        service.suspendre(d.id(), "test");
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            assertThat(agent.direBonjour(d.nom(), "1.0.0").suspendu()).isTrue();
        }
    }

    @Test
    void jetonRegenereFermeLaSession() throws Exception {
        Declare d = declarer(null);
        String nouveau;
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            JsonNode reponse = rest().post().uri("/api/v1/agents/" + d.id() + "/jeton").retrieve()
                    .body(JsonNode.class);
            nouveau = reponse.get("jeton").asText();
            assertThat(agent.attendreFermeture(DELAI)).as("session fermée par la régénération").isTrue();
        }
        sonder("agent hors ligne après la révocation", () -> !registre.estConnecteIci(d.id()));
        // Review Focus 5 : l'ancien jeton est refusé, le nouveau ouvre une session
        assertThat(FauxAgent.refus(FauxAgent.url(port), d.jeton())).isEqualTo(401);
        try (FauxAgent agent = FauxAgent.connecter(port, nouveau)) {
            assertThat(agent.direBonjour(d.nom(), "1.0.0")).isNotNull();
        }
    }

    @Test
    void jetonChangeSurUneAutreRepliqueFermeAuBattement() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            // R5 : régénération faite par une autre réplique, donc sans événement local
            jdbc.update("update agent set jeton_empreinte = ? where id = ?", "b".repeat(64), d.id());
            agent.battre(0);
            assertThat(agent.attendreFermeture(DELAI)).as("fermée au battement suivant").isTrue();
        }
        sonder("session retirée", () -> !registre.estConnecteIci(d.id()));
        assertThat(FauxAgent.refus(FauxAgent.url(port), d.jeton())).isEqualTo(401);
    }

    @Test
    void agentSupprimeFermeAuBattement() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            jdbc.update("delete from agent where id = ?", d.id());
            agent.battre(0);
            assertThat(agent.attendreFermeture(DELAI)).as("fermée au battement suivant").isTrue();
        }
        sonder("session retirée", () -> !registre.estConnecteIci(d.id()));
    }

    @Test
    void connexionRemplaceeSurUneAutreRepliqueFermeeAuBattement() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            SessionAgent ici = registre.session(d.id()).orElseThrow();
            // une connexion plus récente du même agent a été prise par l'autre réplique (la dernière gagne)
            jdbc.update("update agent set replique_connectee = ?, session_id = ? where id = ?",
                    "autre-replique", "autre-session", d.id());
            agent.battre(0);
            assertThat(agent.attendreFermeture(DELAI)).isTrue();
            sonder("fin de la session, nettoyage en base compris", ici::estTerminee);
        }
        Agent a = enBase(d.id());
        assertThat(a.getRepliqueConnectee()).as("la connexion de l'autre réplique est conservée")
                .isEqualTo("autre-replique");
        assertThat(a.getSessionId()).isEqualTo("autre-session");
    }

    @Test
    void sessionMuetteFermee() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            registre.fermerLesSessionsMuettes(Duration.ofHours(1), Duration.ZERO);
            assertThat(agent.estOuvert()).as("pas muette depuis une heure").isTrue();
            registre.fermerLesSessionsMuettes(Duration.ZERO, Duration.ofHours(1));
            assertThat(agent.attendreFermeture(DELAI)).as("muette au-delà du délai : fermée").isTrue();
        }
        sonder("session retirée", () -> !registre.estConnecteIci(d.id()));
    }

    @Test
    void uneSessionSansBonjourEstFermeeMalgreSesMessages() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            // avant le BONJOUR, rien d'autre n'entretient la session : ni battement, ni texte quelconque
            agent.battre(0);
            agent.envoyerBrut("n'importe quoi");
            agent.battre(0);
            registre.fermerLesSessionsMuettes(Duration.ofHours(1), Duration.ofHours(1));
            assertThat(agent.estOuvert()).as("délai du BONJOUR non écoulé").isTrue();
            registre.fermerLesSessionsMuettes(Duration.ofHours(1), Duration.ZERO);
            assertThat(agent.attendreFermeture(DELAI)).as("pas de BONJOUR dans le délai : fermée").isTrue();
        }
        assertThat(registre.estConnecteIci(d.id())).isFalse();
    }

    @Test
    void leDelaiDuBonjourNeConcernePasUneSessionAccueillie() throws Exception {
        Declare d = declarer(null);
        try (FauxAgent agent = FauxAgent.connecter(port, d.jeton())) {
            agent.direBonjour(d.nom(), "1.0.0");
            registre.fermerLesSessionsMuettes(Duration.ofHours(1), Duration.ZERO);
            jdbc.update("update agent set dernier_contact = ? where id = ?",
                    Timestamp.from(Instant.parse("2000-01-01T00:00:00Z")), d.id());
            agent.battre(0); // traité seulement si la session est restée ouverte
            sonder("battement traité après le balayage",
                    () -> enBase(d.id()).getDernierContact().isAfter(Instant.parse("2001-01-01T00:00:00Z")));
            assertThat(agent.estOuvert()).isTrue();
        }
    }
}
