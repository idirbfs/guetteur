package com.homelab.app;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.run.CommitAsynchrone;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Commit asynchrone local (#160) sur un vrai PostgreSQL : {@code SET LOCAL} ne vaut que pour la transaction courante (la
 * connexion rendue au pool revient en commit synchrone) et les lots du moteur l'appliquent sans erreur.
 */
@TestPropertySource(properties = "scheduler.base.commit-asynchrone=true")
class CommitAsynchronePostgresTest extends AbstractPostgresTest {

    @Autowired CommitAsynchrone commitAsynchrone;
    @Autowired RunStateService runState;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactions;

    @Test
    void leReglageNeVautQueDansLaTransaction() {
        assertThat(commitAsynchrone.actif()).isTrue();
        String serveur = jdbc.queryForObject("show synchronous_commit", String.class);
        String dedans = transactions.execute(tx -> {
            // le PostgreSQL embarqué des tests peut déjà tourner en asynchrone : on part d'un commit synchrone
            jdbc.execute("SET LOCAL synchronous_commit = on");
            commitAsynchrone.appliquer();
            return jdbc.queryForObject("show synchronous_commit", String.class);
        });
        assertThat(dedans).isEqualTo("off");
        // hors transaction : réglage du serveur, le SET LOCAL n'a pas survécu au commit
        assertThat(jdbc.queryForObject("show synchronous_commit", String.class)).isEqualTo(serveur);
    }

    @Test
    void sansTransactionRienNEstApplique() {
        String serveur = jdbc.queryForObject("show synchronous_commit", String.class);
        commitAsynchrone.appliquer();
        assertThat(jdbc.queryForObject("show synchronous_commit", String.class)).isEqualTo(serveur);
    }

    @Test
    void lesLotsDuMoteurPassentEnCommitAsynchrone() {
        // lot vide : aucune ligne, mais la transaction applique le réglage et valide sans erreur
        assertThat(runState.casRunLot(List.of(), RunStatus.WAITING, RunStatus.PENDING)).isEmpty();
        assertThat(runState.demarrerProductionsLot(List.of(), java.time.Instant.now())).isZero();
    }
}
