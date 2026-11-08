package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/** Les migrations Flyway doivent s'appliquer sur un vrai PostgreSQL (pas seulement H2 en mode PostgreSQL). */
class PostgresMigrationsTest extends AbstractPostgresTest {

    @Autowired JdbcTemplate jdbc;

    @Test
    void toutesLesMigrationsSontAppliqueesSurPostgres() {
        String version = jdbc.queryForObject("select version()", String.class);
        assertThat(version).startsWith("PostgreSQL 16");

        Integer echecs = jdbc.queryForObject(
                "select count(*) from flyway_schema_history where success = false", Integer.class);
        assertThat(echecs).isZero();

        Integer appliquees = jdbc.queryForObject(
                "select count(*) from flyway_schema_history where success = true and version is not null", Integer.class);
        assertThat(appliquees).isGreaterThanOrEqualTo(6);
    }

    @Test
    void lesTablesDuMoteurExistent() {
        for (String table : new String[]{"application", "job", "chain", "production", "run", "scheduler_lease", "agent_node"}) {
            Integer n = jdbc.queryForObject(
                    "select count(*) from information_schema.tables where table_schema = 'public' and table_name = ?",
                    Integer.class, table);
            assertThat(n).as("table %s", table).isEqualTo(1);
        }
    }
}
