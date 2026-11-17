package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code ouvrirSession} sur un vrai PostgreSQL : H2 accepte des valeurs (NUL, paramètres nuls) que PostgreSQL refuse. */
class AgentInstancePostgresTest extends AbstractPostgresTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired AgentService service;
    @Autowired AgentRepository agents;
    @Autowired JdbcTemplate jdbc;

    private Long id;
    private String empreinte;

    private void creer() {
        AgentService.AgentCree c = service.creer("pg-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test");
        id = c.agent().getId();
        empreinte = c.agent().getJetonEmpreinte();
    }

    private int ouvrir(String instance, String sessionId) {
        return ouvrir(instance, sessionId, Instant.now());
    }

    private int ouvrir(String instance, String sessionId, Instant maintenant) {
        return agents.ouvrirSession(id, empreinte, "1.0", 1, "h", "Linux", "21", "rep-1", sessionId, maintenant,
                null, instance, instance == null ? "" : instance, instance == null,
                Instant.now().minusSeconds(30));
    }

    private String sessionId() {
        return jdbc.queryForObject("select session_id from agent where id = ?", String.class, id);
    }

    @Test
    void sansInstance() {
        creer();
        assertThat(ouvrir(null, "s1")).isEqualTo(1);
        assertThat(ouvrir(null, "s2")).as("la dernière connexion gagne").isEqualTo(1);
        assertThat(sessionId()).isEqualTo("s2");
        assertThat(jdbc.queryForObject("select session_instance from agent where id = ?", String.class, id)).isNull();
    }

    @Test
    void memeInstance() {
        creer();
        assertThat(ouvrir("A", "s1")).isEqualTo(1);
        assertThat(ouvrir("A", "s2")).isEqualTo(1);
        assertThat(sessionId()).isEqualTo("s2");
    }

    @Test
    void autreInstanceAvecSessionVivante() {
        creer();
        assertThat(ouvrir("A", "s1")).isEqualTo(1);
        assertThat(ouvrir("B", "s2")).isZero();
        assertThat(sessionId()).isEqualTo("s1");
        assertThat(ouvrir(null, "s3")).as("sans instance : jamais de conflit").isEqualTo(1);
    }

    @Test
    void autreInstanceAvecSessionMorte() {
        creer();
        // dernier contact enregistré par Hibernate (même conversion de fuseau que la comparaison à la seuil)
        assertThat(ouvrir("A", "s1", Instant.now().minusSeconds(120))).isEqualTo(1);
        assertThat(ouvrir("B", "s2")).isEqualTo(1);
        assertThat(sessionId()).isEqualTo("s2");
        assertThat(jdbc.queryForObject("select session_instance from agent where id = ?", String.class, id))
                .isEqualTo("B");
    }
}
