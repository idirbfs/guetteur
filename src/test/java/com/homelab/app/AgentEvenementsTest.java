package com.homelab.app;

import com.homelab.app.agent.AgentJetonRegenere;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.AgentSuspensionChangee;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Événements consommés par la connexion WebSocket (Task 5) : publiés dans la transaction du service, ils ne parviennent
 * à un {@code @TransactionalEventListener(AFTER_COMMIT)} qu'une fois la modification validée ; une transaction annulée
 * n'en émet aucun.
 */
@SpringBootTest
@Import(AgentEvenementsTest.Ecouteur.class)
class AgentEvenementsTest {

    /** Enregistre chaque événement avec la valeur lue, depuis un AUTRE fil (autre connexion), au moment de la livraison. */
    @Component
    static class Ecouteur {
        final List<String> recus = new CopyOnWriteArrayList<>();
        @Autowired JdbcTemplate jdbc;

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
        void suspension(AgentSuspensionChangee e) throws Exception {
            Boolean enBase = CompletableFuture.supplyAsync(() ->
                    jdbc.queryForObject("select suspendu from agent where id = ?", Boolean.class, e.agentId())).get();
            recus.add("suspension:" + e.agentId() + ":" + e.suspendu() + ":base=" + enBase);
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
        void jeton(AgentJetonRegenere e) throws Exception {
            String empreinte = CompletableFuture.supplyAsync(() ->
                    jdbc.queryForObject("select jeton_empreinte from agent where id = ?", String.class, e.agentId()))
                    .get();
            recus.add("jeton:" + e.agentId() + ":" + empreinte);
        }
    }

    @Autowired AgentService service;
    @Autowired Ecouteur ecouteur;
    @Autowired TransactionTemplate transaction;
    @Autowired JdbcTemplate jdbc;

    private Long agent(String nom) {
        return service.creer(nom, null, null, "test").agent().getId();
    }

    @Test
    void suspensionEtReprisePubliantLEvenementApresLeCommit() {
        Long id = agent("evt-suspension-" + System.nanoTime());
        service.suspendre(id, "test");
        service.reprendre(id, "test");
        assertThat(ecouteur.recus).contains(
                "suspension:" + id + ":true:base=true",
                "suspension:" + id + ":false:base=false");
    }

    @Test
    void laRegenerationPublieLEvenementAvecLaNouvelleEmpreinteDejaEnBase() {
        Long id = agent("evt-jeton-" + System.nanoTime());
        service.regenererJeton(id, "test");
        String empreinte = jdbc.queryForObject("select jeton_empreinte from agent where id = ?", String.class, id);
        assertThat(ecouteur.recus).contains("jeton:" + id + ":" + empreinte);
    }

    @Test
    void uneTransactionAnnuleeNePublieRien() {
        Long id = agent("evt-annule-" + System.nanoTime());
        transaction.executeWithoutResult(s -> {
            service.suspendre(id, "test");
            service.regenererJeton(id, "test");
            s.setRollbackOnly();
        });
        assertThat(ecouteur.recus).noneMatch(r -> r.startsWith("suspension:" + id + ":") || r.startsWith("jeton:" + id + ":"));
        assertThat(jdbc.queryForObject("select suspendu from agent where id = ?", Boolean.class, id)).isFalse();
    }

    @Test
    void sansChangementAucunEvenement() {
        Long id = agent("evt-idempotent-" + System.nanoTime());
        service.reprendre(id, "test"); // déjà actif
        assertThat(ecouteur.recus).noneMatch(r -> r.startsWith("suspension:" + id + ":"));
    }
}
