package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V20 + V21 sur un jeu de données représentatif (H2, MODE=PostgreSQL). */
class MigrationHierarchieTest {

    @Test
    void migrationSurDonneesRepresentatives() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_hierarchie;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        MigrationHierarchieSupport.verifier(MigrationHierarchieSupport.migrerAvecDonnees(ds));
    }

    @Test
    void migrationSurBaseVideNeCreeQueLEnvironnementAncienSansAudit() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_vide;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        org.flywaydb.core.Flyway.configure().dataSource(ds).configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration").load().migrate();
        var j = new org.springframework.jdbc.core.JdbcTemplate(ds);
        org.assertj.core.api.Assertions.assertThat(j.queryForObject("select count(*) from environment where code='_OLD_'", Integer.class)).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(j.queryForObject("select count(*) from audit_log", Integer.class)).isZero();
    }
}
