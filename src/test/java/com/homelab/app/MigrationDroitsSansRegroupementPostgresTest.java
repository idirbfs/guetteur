package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

/** V39 sur un vrai PostgreSQL embarqué, avec le même jeu de données que le test H2. */
class MigrationDroitsSansRegroupementPostgresTest {

    @Test
    void conversionDesDroitsSurPostgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            MigrationDroitsSansRegroupementSupport.migrerEtVerifier(pg.getPostgresDatabase());
        }
    }
}
