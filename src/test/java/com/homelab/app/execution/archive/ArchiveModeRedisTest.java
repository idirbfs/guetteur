package com.homelab.app.execution.archive;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.runs.CumulRuns;
import com.homelab.app.scheduler.LeaseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Câblage du mode redis (magasin en mémoire) : l'archiveur existe, la boucle suit {@code scheduler.enabled}, les cumuls viennent de l'archive. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class ArchiveModeRedisTest {

    @Autowired Archiveur archiveur;
    @Autowired MagasinExecutions magasin;
    @Autowired FixturesArchive fixtures;
    @Autowired JdbcTemplate jdbc;
    @Autowired CumulRuns cumul;
    @Autowired LeaseService lease;
    @Autowired ApplicationContext contexte;

    @Test
    void archiveurCableEtBoucleAbsenteSansScheduler() {
        assertThat(contexte.getBeanNamesForType(EcritureArchive.class)).hasSize(1);
        assertThat(contexte.getBeanNamesForType(BoucleArchive.class)).isEmpty(); // scheduler.enabled=false en test
        var c = fixtures.contexte("MODE");
        Instant debut = Instant.now().minus(1, ChronoUnit.HOURS);
        long p = FixturesArchive.id();
        magasin.creerProduction(new EtatProduction(p, c.chaine().getId(), LocalDate.of(2044, 1, 1), 0, ProductionStatus.DONE_OK,
                        1, null),
                List.of(new EtatRun(FixturesArchive.id(), p, c.etape().getId(), c.job().getId(), JobType.SHELL,
                        RunStatus.DONE_OK, 1, debut, debut.plusSeconds(1), "pod-a", 0, null, false, null)));
        magasin.demanderArchivage(p);

        assertThat(archiveur.cycle()).isEqualTo(1);

        assertThat(jdbc.queryForObject("select count(*) from run where production_id = ?", Integer.class, p)).isEqualTo(1);
        assertThat(magasin.production(p)).isEmpty();
    }

    /** En mode redis le parcours de la table run est coupé : l'archive est la seule source des cumuls (pas de doublon). */
    @Test
    void cumulRunsNeParcourtPlusLaTableRun() {
        var c = fixtures.contexte("MODE");
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)));
        }
        long p = FixturesArchive.id();
        Instant fin = Instant.now().minusSeconds(60);
        jdbc.update("insert into production (id, chain_id, date_production, occurrence, status) values (?, ?, ?, 0, 'DONE_OK')",
                p, c.chaine().getId(), java.sql.Date.valueOf(LocalDate.of(2044, 1, 2)));
        jdbc.update("insert into run (id, production_id, chain_step_id, job_id, status, attempt, started_at, ended_at,"
                        + " fin_enregistree_le) values (?, ?, ?, ?, 'DONE_OK', 1, ?, ?, ?)", FixturesArchive.id(), p,
                c.etape().getId(), c.job().getId(), Timestamp.from(fin.minusSeconds(1)), Timestamp.from(fin), Timestamp.from(fin));

        assertThat(cumul.passer()).isZero();

        assertThat(jdbc.queryForObject("select count(*) from run_stat_jour where chain_id = ?", Integer.class,
                c.chaine().getId())).isZero();
    }
}
