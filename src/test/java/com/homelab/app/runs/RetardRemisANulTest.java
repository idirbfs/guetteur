package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.OperatorService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Un run remis à zéro (reprise, forçage, relance complète) perd son ancien retard : sinon il serait recompté à la seconde fin. */
@SpringBootTest
class RetardRemisANulTest {

    @Autowired FixturesRuns fixtures;
    @Autowired RunRepository runs;
    @Autowired OperatorService operateur;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tm;

    private Run avecRetard(FixturesRuns.Contexte c, RunStatus statut) {
        Run r = fixtures.run(c, statut);
        jdbc.update("update run set retard_ms = 777, fin_enregistree_le = ? where id = ?", Timestamp.from(Instant.now()), r.getId());
        return r;
    }

    private Long retard(Run r) {
        return jdbc.queryForObject("select retard_ms from run where id = ?", Long.class, r.getId());
    }

    private void enTx(Runnable r) {
        new TransactionTemplate(tm).executeWithoutResult(s -> r.run());
    }

    @Test
    void resetForResumeEffaceLeRetard() {
        var c = fixtures.contexte("RAZ", JobType.SHELL);
        Run r = avecRetard(c, RunStatus.DONE_KO);
        enTx(() -> runs.resetForResume(r.getProduction().getId(), List.of(RunStatus.DONE_KO), RunStatus.WAITING));
        assertThat(retard(r)).isNull();
    }

    @Test
    void resetSkippedForResumeEffaceLeRetard() {
        var c = fixtures.contexte("RAZ", JobType.SHELL);
        Run r = avecRetard(c, RunStatus.SKIPPED);
        enTx(() -> runs.resetSkippedForResume(r.getProduction().getId(), RunStatus.SKIPPED, RunStatus.WAITING));
        assertThat(retard(r)).isNull();
    }

    @Test
    void resetErreursApplicationEffaceLeRetard() {
        var c = fixtures.contexte("RAZ", JobType.ERREUR_APPLICATION);
        Run r = avecRetard(c, RunStatus.DONE_OK);
        enTx(() -> runs.resetErreursApplicationForResume(r.getProduction().getId(), RunStatus.WAITING));
        assertThat(retard(r)).isNull();
    }

    @Test
    void rerunProductionEffaceLeRetard() {
        var c = fixtures.contexte("RAZ", JobType.SHELL);
        Run r = avecRetard(c, RunStatus.DONE_KO);
        jdbc.update("update production set status = 'DONE_KO' where id = ?", r.getProduction().getId());
        operateur.rerunProduction(r.getProduction().getId(), "test");
        assertThat(retard(r)).isNull();
    }
}
