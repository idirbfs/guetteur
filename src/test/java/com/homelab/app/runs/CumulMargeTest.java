package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Marge du cumul ({@code scheduler.runs.cumul-marge-ms}) : une fin enregistrée tardivement (transaction longue) n'est pas perdue. */
@SpringBootTest(properties = "scheduler.runs.cumul-marge-ms=120000")
class CumulMargeTest {

    @Autowired FixturesRuns fixtures;
    @Autowired CumulRuns cumul;
    @Autowired RunStateService runState;
    @Autowired LeaseService lease;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager tm;
    @Autowired SchedulerProperties proprietes;

    @BeforeEach
    void leader() {
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(Instant.now().minus(10, ChronoUnit.MINUTES)));
        }
    }

    private Run termine(FixturesRuns.Contexte c, long ilYa) {
        Run r = fixtures.run(c, RunStatus.RUNNING);
        assertThat(runState.casRun(r.getId(), RunStatus.RUNNING, RunStatus.DONE_OK)).isTrue();
        Instant debut = Instant.now().minusSeconds(ilYa + 1);
        jdbc.update("update run set started_at = ?, ended_at = ?, fin_enregistree_le = ? where id = ?",
                Timestamp.from(debut), Timestamp.from(debut.plusMillis(500)),
                Timestamp.from(Instant.now().minusSeconds(ilYa)), r.getId());
        return r;
    }

    private long nb(FixturesRuns.Contexte c) {
        Number n = jdbc.queryForObject("select coalesce(sum(nb), 0) from run_stat_heure where chain_id = ? and statut = 'DONE_OK'",
                Number.class, c.chaine().getId());
        return n.longValue();
    }

    @Test
    void uneFinRecenteAttendLaMargeConfiguree() {
        var c = fixtures.contexte("MRG", JobType.SHELL);
        termine(c, 60);

        cumul.passer();

        assertThat(nb(c)).as("fin il y a 60 s < marge de 120 s : pas encore cumulée").isZero();
    }

    @Test
    void uneFinCommiteeTardivementNEstPasPerdue() {
        var c = fixtures.contexte("MRG", JobType.SHELL);
        Run a = termine(c, 10);
        cumul.passer(); // le passage a lieu AVANT que la fin B (horodatée il y a 60 s) soit commitée
        Run b = termine(c, 60);

        // 3 minutes plus tard : tout est au-delà de la marge
        ClockService plusTard = new ClockService(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(3)), proprietes);
        CumulRuns futur = new CumulRuns(jdbc, tm, lease, plusTard, 0, 1000, 120_000);
        futur.passer();

        assertThat(nb(c)).as("A et B comptés").isEqualTo(2);
        assertThat(a.getId()).isNotEqualTo(b.getId());
    }
}
