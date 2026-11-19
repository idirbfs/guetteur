package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V43 sur un jeu de données représentatif (H2, MODE=PostgreSQL). */
class MigrationJobsPropresTest {

    @Test
    void jobsPropresEtObligatoires() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_jobs_propres;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        MigrationJobsPropresSupport.migrerEtVerifier(ds);
    }
}
