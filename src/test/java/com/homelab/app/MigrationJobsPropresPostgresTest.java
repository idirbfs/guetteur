package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

/** V43 sur un vrai PostgreSQL embarqué, avec le même jeu de données que le test H2. */
class MigrationJobsPropresPostgresTest {

    @Test
    void jobsPropresEtObligatoiresSurPostgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            MigrationJobsPropresSupport.migrerEtVerifier(pg.getPostgresDatabase());
        }
    }
}
