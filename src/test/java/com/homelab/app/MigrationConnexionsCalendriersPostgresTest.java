package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

/** V42 sur un vrai PostgreSQL embarqué, avec le même jeu de données que le test H2. */
class MigrationConnexionsCalendriersPostgresTest {

    @Test
    void connexionsEtCalendriersSurPostgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            MigrationConnexionsCalendriersSupport.migrerEtVerifier(pg.getPostgresDatabase());
        }
    }
}
