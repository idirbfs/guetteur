package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V39 sur un jeu de données représentatif (H2, MODE=PostgreSQL). */
class MigrationDroitsSansRegroupementTest {

    @Test
    void conversionDesDroitsDAncienRegroupement() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_droits_sans_regroupement;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        MigrationDroitsSansRegroupementSupport.migrerEtVerifier(ds);
    }
}
