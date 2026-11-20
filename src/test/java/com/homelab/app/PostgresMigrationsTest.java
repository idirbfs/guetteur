package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/** Les migrations Flyway doivent s'appliquer sur un vrai PostgreSQL (pas seulement H2 en mode PostgreSQL). */
class PostgresMigrationsTest extends AbstractPostgresTest {

    @Autowired JdbcTemplate jdbc;

    @Test
    void toutesLesMigrationsDuClasspathSontAppliqueesSurPostgres() throws IOException {
        String version = jdbc.queryForObject("select version()", String.class);
        assertThat(version).startsWith("PostgreSQL 16");

        Integer echecs = jdbc.queryForObject(
                "select count(*) from flyway_schema_history where success = false", Integer.class);
        assertThat(echecs).isZero();

        // Le nombre attendu vient des fichiers V*.sql eux-mêmes : le test ne se périme pas à chaque migration.
        // (SQL et migrations Java : classes V*.java compilées dans db/migration)
        var resolveur = new PathMatchingResourcePatternResolver();
        int attendues = resolveur.getResources("classpath:db/migration/V*.sql").length
                + resolveur.getResources("classpath:db/migration/V*.class").length;
        Integer appliquees = jdbc.queryForObject(
                "select count(*) from flyway_schema_history where success = true and version is not null", Integer.class);
        assertThat(attendues).isGreaterThanOrEqualTo(5);
        assertThat(appliquees).isEqualTo(attendues);
    }

    @Test
    void lesTablesDuMoteurExistent() {
        for (String table : new String[]{"job", "chain", "production", "run", "scheduler_lease"}) {
            Integer n = jdbc.queryForObject(
                    "select count(*) from information_schema.tables where table_schema = 'public' and table_name = ?",
                    Integer.class, table);
            assertThat(n).as("table %s", table).isEqualTo(1);
        }
        // l'ancien regroupement a disparu (V44)
        assertThat(jdbc.queryForObject(
                "select count(*) from information_schema.tables where table_schema = 'public' and table_name = 'application'",
                Integer.class)).isZero();
    }
}
