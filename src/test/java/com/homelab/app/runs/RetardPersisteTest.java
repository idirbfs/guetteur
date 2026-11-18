package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.MetriquesSla;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Le retard de démarrage mesuré pour le SLA est aussi écrit sur le run ({@code run.retard_ms}). */
@SpringBootTest
class RetardPersisteTest {

    @Autowired FixturesRuns fixtures;
    @Autowired RunRepository runs;
    @Autowired MetriquesSla sla;
    @Autowired JdbcTemplate jdbc;

    @Test
    void leRetardMesureEstEcritSurLeRun() {
        var c = fixtures.contexte("RET", JobType.SHELL);
        Run r = fixtures.run(c, RunStatus.RUNNING);
        Instant prevu = Instant.parse("2040-01-01T10:00:00Z");
        r.setScheduledAt(prevu);
        r.setStartedAt(prevu.plusMillis(1234));
        runs.saveAndFlush(r);

        sla.demarrage(r.getId());

        assertThat(jdbc.queryForObject("select retard_ms from run where id = ?", Long.class, r.getId())).isEqualTo(1234L);
    }
}
