package com.homelab.app.execution.archive;

import com.homelab.app.AbstractPostgresTest;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.runs.CumulRuns;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** L'archive sur un vrai PostgreSQL : ON CONFLICT, horodatages, types et cumuls. */
class ArchivePostgresTest extends AbstractPostgresTest {

    @Autowired FixturesArchive fixtures;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tm;
    @Autowired CumulRuns cumul;
    @Autowired RunRepository runs;

    @Test
    void archiveIdempotenteSurPostgres() {
        var c = fixtures.contexte("ARCPG");
        Instant debut = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
        long p = FixturesArchive.id();
        EtatRun ok = new EtatRun(FixturesArchive.id(), p, c.etape().getId(), c.job().getId(), JobType.SHELL, RunStatus.DONE_OK,
                1, debut, debut.plusSeconds(2), "pod-a", 0, null, false, "ok");
        EtatRun ko = new EtatRun(FixturesArchive.id(), p, c.etape().getId(), c.job().getId(), JobType.SHELL, RunStatus.DONE_KO,
                2, debut, debut.plusSeconds(3), "pod-a", 1, null, false, null);
        ProductionArchivable a = new ProductionArchivable(
                new EtatProduction(p, c.chaine().getId(), LocalDate.of(2041, 3, 5), 0, ProductionStatus.DONE_KO, 1, null),
                Map.of("fin", debut.plusSeconds(3).toString()),
                List.of(new ProductionArchivable.RunArchivable(ok, Map.of("retardMs", "12", "sortie", "pod-x")),
                        new ProductionArchivable.RunArchivable(ko, Map.of())));
        EcritureArchive ecriture = new EcritureArchive(jdbc, tm, cumul);

        assertThat(ecriture.archiverUne(a)).isEqualTo(EcritureArchive.Issue.ARCHIVEE);
        assertThat(ecriture.archiverUne(a)).isEqualTo(EcritureArchive.Issue.DEJA_ARCHIVEE);
        assertThat(ecriture.archiverLot(List.of(a)).get(p)).isEqualTo(EcritureArchive.Issue.DEJA_ARCHIVEE);

        // lecture JDBC (fuseau de la JVM, comme l'écriture) : la comparaison avec JPA suppose une JVM en UTC, comme en production
        Run r = runs.findById(ok.id()).orElseThrow();
        assertThat(jdbc.queryForObject("select started_at from run where id = ?", java.sql.Timestamp.class, ok.id()).toInstant())
                .isEqualTo(debut);
        assertThat(jdbc.queryForObject("select ended_at from run where id = ?", java.sql.Timestamp.class, ok.id()).toInstant())
                .isEqualTo(debut.plusSeconds(2));
        assertThat(r.getRetardMs()).isEqualTo(12L);
        assertThat(jdbc.queryForObject("select count(*) from run where production_id = ?", Integer.class, p)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select sum(nb) from run_stat_jour where chain_id = ? and statut = 'DONE_OK'",
                Long.class, c.chaine().getId())).isEqualTo(1L);
        assertThat(jdbc.queryForObject("select sum(nb_relances) from run_stat_jour where chain_id = ? and statut = 'DONE_KO'",
                Long.class, c.chaine().getId())).isEqualTo(1L);
    }
}
