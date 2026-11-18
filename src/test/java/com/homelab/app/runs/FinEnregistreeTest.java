package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code run.fin_enregistree_le} : heure serveur de la transition terminale (filigrane des cumuls, spec page Runs §4.1). */
@SpringBootTest
class FinEnregistreeTest {

    @Autowired FixturesRuns fixtures;
    @Autowired RunRepository runs;
    @Autowired RunStateService runState;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager tx;

    private <T> T enTx(java.util.function.Supplier<T> f) {
        return new org.springframework.transaction.support.TransactionTemplate(tx).execute(s -> f.get());
    }

    private Instant fin(Run r) {
        Timestamp t = jdbc.queryForObject("select fin_enregistree_le from run where id = ?", Timestamp.class, r.getId());
        return t == null ? null : t.toInstant();
    }

    @Test
    void uneTransitionTerminalePoseLaFinEnregistree() {
        var c = fixtures.contexte("FIN", JobType.SHELL);
        Instant avant = Instant.now().minusSeconds(1);
        for (var cas : List.of(List.of(RunStatus.RUNNING, RunStatus.DONE_OK), List.of(RunStatus.RUNNING, RunStatus.DONE_KO),
                List.of(RunStatus.WAITING, RunStatus.SKIPPED), List.of(RunStatus.PENDING, RunStatus.ABORTED))) {
            Run r = fixtures.run(c, cas.get(0));
            assertThat(runState.casRun(r.getId(), cas.get(0), cas.get(1))).isTrue();
            assertThat(fin(r)).as("%s -> %s", cas.get(0), cas.get(1)).isNotNull().isAfter(avant);
        }
        Run actif = fixtures.run(c, RunStatus.RUNNING);
        runState.casRun(actif.getId(), RunStatus.RUNNING, RunStatus.PENDING);
        assertThat(fin(actif)).as("relance : pas une fin").isNull();
    }

    @Test
    void unRerunEffaceLaFinEnregistree() {
        var c = fixtures.contexte("FIN", JobType.SHELL);
        Run r = fixtures.run(c, RunStatus.RUNNING);
        runState.casRun(r.getId(), RunStatus.RUNNING, RunStatus.DONE_KO);
        assertThat(fin(r)).isNotNull();

        enTx(() -> runs.resetForResume(r.getProduction().getId(), List.of(RunStatus.DONE_KO), RunStatus.WAITING));

        assertThat(fin(r)).isNull();
    }

    @Test
    void lAgentPoseLaFinEnregistreeMemeAvecUneFinDansLePasse() {
        var c = fixtures.contexte("FIN", JobType.SHELL);
        Run r = fixtures.run(c, RunStatus.RUNNING);
        String lancement = UUID.randomUUID().toString();
        jdbc.update("update run set lancement_id = ? where id = ?", lancement, r.getId());
        Instant ilYA2h = Instant.now().minus(Duration.ofHours(2));

        assertThat(runState.terminerAgent(r.getId(), lancement, RunStatus.DONE_OK, 0, null, ilYA2h)).isTrue();

        assertThat(fin(r)).as("heure serveur, pas la fin datée de l'agent").isAfter(Instant.now().minusSeconds(30));
    }
}
