package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V42 sur un jeu de données représentatif (H2, MODE=PostgreSQL). */
class MigrationConnexionsCalendriersTest {

    @Test
    void connexionsEtCalendriersParEnvironnement() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_connexions_calendriers;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        MigrationConnexionsCalendriersSupport.migrerEtVerifier(ds);
    }
}
