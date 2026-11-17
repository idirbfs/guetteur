package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Schéma V32 : instance de session et trace du refus d'une connexion concurrente (requêtes du dépôt). */
@SpringBootTest
class AgentInstanceSchemaTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String SANS = "\u0000sans";

    @Autowired AgentService service;
    @Autowired AgentRepository agents;
    @Autowired JdbcTemplate jdbc;

    private record Cree(Long id, String empreinte) {
    }

    private Cree creer() {
        AgentService.AgentCree c = service.creer("inst-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test");
        return new Cree(c.agent().getId(), c.agent().getJetonEmpreinte());
    }

    private int ouvrir(Cree a, String instance, String hote, String sessionId, Instant seuil) {
        return agents.ouvrirSession(a.id(), a.empreinte(), "1.0", 1, hote, "Linux", "21", "replique-1", sessionId,
                Instant.now(), null, instance, instance == null ? SANS : instance, instance == null, seuil);
    }

    private Map<String, Object> ligne(Long id) {
        return jdbc.queryForMap("select * from agent where id = ?", id);
    }

    @Test
    void lesTroisColonnesExistentEtSontNullParDefaut() {
        Cree a = creer();
        Map<String, Object> l = ligne(a.id());
        assertThat(l.get("SESSION_INSTANCE")).isNull();
        assertThat(l.get("CONNEXION_REFUSEE_LE")).isNull();
        assertThat(l.get("CONNEXION_REFUSEE_HOTE")).isNull();
    }

    @Test
    void ouvrirSessionRefuseUneInstanceDifferenteFaceAUneSessionVivante() {
        Cree a = creer();
        Instant seuil = Instant.now().minusSeconds(30);
        assertThat(ouvrir(a, "A", "hote-A", "s1", seuil)).isEqualTo(1);
        Map<String, Object> avant = ligne(a.id());

        assertThat(ouvrir(a, "B", "hote-B", "s2", seuil)).isZero();
        Map<String, Object> apres = ligne(a.id());
        assertThat(apres.get("VERSION")).isEqualTo(avant.get("VERSION"));
        assertThat(apres.get("HOTE")).isEqualTo("hote-A");
        assertThat(apres.get("SESSION_ID")).isEqualTo("s1");
        assertThat(apres.get("SESSION_INSTANCE")).isEqualTo("A");

        assertThat(ouvrir(a, "A", "hote-A2", "s3", seuil)).as("même instance").isEqualTo(1);
        assertThat(ouvrir(a, null, "hote-N", "s4", seuil)).as("sans instance").isEqualTo(1);
        assertThat(ligne(a.id()).get("SESSION_INSTANCE")).as("session sans instance").isNull();

        assertThat(ouvrir(a, "A", "hote-A", "s5", seuil)).isEqualTo(1);
        jdbc.update("update agent set dernier_contact = ? where id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(120)), a.id());
        assertThat(ouvrir(a, "B", "hote-B", "s6", seuil)).as("session non vivante").isEqualTo(1);
        assertThat(ligne(a.id()).get("SESSION_INSTANCE")).isEqualTo("B");
    }

    @Test
    void marquerConnexionRefuseeNeToucheQueSesColonnes() {
        Cree a = creer();
        assertThat(ouvrir(a, "A", "hote-A", "s1", Instant.now().minusSeconds(30))).isEqualTo(1);
        Map<String, Object> avant = ligne(a.id());

        assertThat(agents.marquerConnexionRefusee(a.id(), a.empreinte(), Instant.now(), "hote-B")).isEqualTo(1);
        Map<String, Object> apres = ligne(a.id());
        assertThat(apres.get("VERSION")).isEqualTo(avant.get("VERSION"));
        assertThat(apres.get("SESSION_ID")).isEqualTo("s1");
        assertThat(apres.get("CONNEXION_REFUSEE_HOTE")).isEqualTo("hote-B");
        assertThat(apres.get("CONNEXION_REFUSEE_LE")).isNotNull();

        assertThat(agents.marquerConnexionRefusee(a.id(), "autre-empreinte", Instant.now(), "x")).isZero();
    }
}
