package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Capacités annoncées au BONJOUR et garde d'envoi de {@code MAJ_SUPERVISEUR}. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentProtocoleSuperviseurTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final MessageAgent.MajSuperviseur ORDRE =
            new MessageAgent.MajSuperviseur(1L, "1.4.0", "ab".repeat(32), 100L, 21);

    @LocalServerPort int port;
    @Autowired AgentService service;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;

    private static MessageAgent.Bonjour bonjour(String nom, List<String> capacites) {
        return new MessageAgent.Bonjour(nom, "1.0.0", 1, "21.0.5", "Linux", "hote", Instant.now(), List.of(),
                List.of(), capacites);
    }

    private AgentService.AgentCree creer() {
        return service.creer("proto-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test");
    }

    @Test
    void capacitesEnregistreesNormaliseesEtEffaceesALaReconnexion() throws Exception {
        AgentService.AgentCree c = creer();
        Long id = c.agent().getId();
        try (FauxAgent a = FauxAgent.connecter(port, c.jeton())) {
            a.envoyer(bonjour(c.agent().getNom(), List.of(" MAJ_SUPERVISEUR ", "MAJ_SUPERVISEUR", "", "X")));
            a.attendre(MessageAgent.Bienvenue.class, Duration.ofSeconds(10));
            assertThat(agents.findById(id).orElseThrow().getCapacites()).isEqualTo("MAJ_SUPERVISEUR,X");
        }
        try (FauxAgent a = FauxAgent.connecter(port, c.jeton())) {
            a.direBonjour(c.agent().getNom(), "1.0.0");
            assertThat(agents.findById(id).orElseThrow().getCapacites()).isNull();
        }
    }

    @Test
    void agentAncienNeRecoitJamaisMajSuperviseur() throws Exception {
        AgentService.AgentCree c = creer();
        Long id = c.agent().getId();
        assertThat(registre.envoyerMajSuperviseur(id, ORDRE)).as("hors ligne").isFalse();
        try (FauxAgent a = FauxAgent.connecter(port, c.jeton())) {
            a.direBonjour(c.agent().getNom(), "1.0.0"); // sans capacités
            assertThat(registre.envoyerMajSuperviseur(id, ORDRE)).isFalse();
            a.battre(0);
            assertThat(a.recus()).noneMatch(m -> m instanceof MessageAgent.MajSuperviseur);
        }
    }

    @Test
    void agentCapableRecoitMajSuperviseur() throws Exception {
        AgentService.AgentCree c = creer();
        try (FauxAgent a = FauxAgent.connecter(port, c.jeton())) {
            a.envoyer(bonjour(c.agent().getNom(), List.of("MAJ_SUPERVISEUR")));
            a.attendre(MessageAgent.Bienvenue.class, Duration.ofSeconds(10));
            assertThat(registre.envoyerMajSuperviseur(c.agent().getId(), ORDRE)).isTrue();
            assertThat(a.attendre(MessageAgent.MajSuperviseur.class, Duration.ofSeconds(10))).isEqualTo(ORDRE);
            // le rapport est décodé sans effet ni fermeture
            a.envoyer(new MessageAgent.RapportMajSuperviseur(1L, MessageAgent.EtapeMaj.TELECHARGEMENT, null, null));
            a.battre(0);
            assertThat(a.estOuvert()).isTrue();
        }
    }

    @Test
    void reconnexionSansCapaciteNeRecoitJamais() throws Exception {
        AgentService.AgentCree c = creer();
        Long id = c.agent().getId();
        try (FauxAgent premiere = FauxAgent.connecter(port, c.jeton())) {
            premiere.envoyer(bonjour(c.agent().getNom(), List.of("MAJ_SUPERVISEUR")));
            premiere.attendre(MessageAgent.Bienvenue.class, Duration.ofSeconds(10));
            try (FauxAgent seconde = FauxAgent.connecter(port, c.jeton())) {
                seconde.direBonjour(c.agent().getNom(), "1.0.0"); // sans capacités : remplace la première
                assertThat(registre.envoyerMajSuperviseur(id, ORDRE)).isFalse();
                seconde.battre(0);
                assertThat(seconde.recus()).noneMatch(m -> m instanceof MessageAgent.MajSuperviseur);
            }
        }
    }
}
