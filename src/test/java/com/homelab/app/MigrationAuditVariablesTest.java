package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V40 et V41 sur un jeu de données représentatif (H2, MODE=PostgreSQL). */
class MigrationAuditVariablesTest {

    @Test
    void auditEtVariablesSansRegroupement() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_audit_variables;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        MigrationAuditVariablesSupport.migrerEtVerifier(ds);
    }
}
