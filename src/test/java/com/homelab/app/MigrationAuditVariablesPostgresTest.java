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

    @Test
    void v40EnVolumeJointParLaCle() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            long ms = MigrationAuditVariablesSupport.migrerEnVolume(pg.getPostgresDatabase(), 100_000);
            // ~1 s mesurée ; l'ancienne jointure par CAST(id AS VARCHAR) dépassait 10 minutes
            org.assertj.core.api.Assertions.assertThat(ms).as("durée de V40 (ms)").isLessThan(60_000L);
        }
    }
}
