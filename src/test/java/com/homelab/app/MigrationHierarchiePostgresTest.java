package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

/** V20 + V21 sur un vrai PostgreSQL embarqué, avec le même jeu de données que le test H2. */
class MigrationHierarchiePostgresTest {

    @Test
    void migrationSurPostgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            MigrationHierarchieSupport.verifier(MigrationHierarchieSupport.migrerAvecDonnees(pg.getPostgresDatabase()));
        }
    }
}
