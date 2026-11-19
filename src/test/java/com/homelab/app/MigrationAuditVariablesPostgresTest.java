package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

/** V40 et V41 sur un vrai PostgreSQL embarqué, avec le même jeu de données que le test H2. */
class MigrationAuditVariablesPostgresTest {

    @Test
    void auditEtVariablesSurPostgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            MigrationAuditVariablesSupport.migrerEtVerifier(pg.getPostgresDatabase());
        }
    }
}
