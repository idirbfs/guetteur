package com.homelab.app.runs;

import com.homelab.app.AbstractPostgresTest;
import db.migration.V38__IndexRunsPageRuns;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;

/** V38 : un {@code CREATE INDEX CONCURRENTLY} interrompu laisse un index INVALID, que la migration doit recréer. */
class IndexInvalideV38PostgresTest extends AbstractPostgresTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    private boolean valide(String index) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select i.indisvalid from pg_index i join pg_class c on c.oid = i.indexrelid where c.relname = ?", Boolean.class, index));
    }

    @Test
    void unIndexInvalideEstRecree() throws Exception {
        assertThat(valide("idx_run_started_at")).isTrue();
        jdbc.update("update pg_index set indisvalid = false where indexrelid = 'idx_run_started_at'::regclass");
        jdbc.update("update pg_index set indisvalid = false where indexrelid = 'idx_run_fin_enregistree'::regclass");
        assertThat(valide("idx_run_started_at")).isFalse();

        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            V38__IndexRunsPageRuns.creerIndex(c);
        }

        assertThat(valide("idx_run_started_at")).isTrue();
        assertThat(valide("idx_run_fin_enregistree")).isTrue();
    }
}
