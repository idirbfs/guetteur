package com.homelab.app;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** V49 (H2, MODE=PostgreSQL) : plus aucune clé étrangère de production_variable ni de webhook_appel vers production ou run. */
class MigrationSansClesVersProductionTest {

    @Test
    void v49RetireLesCleEtrangeres() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_v49;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).load().migrate();

        try (Connection c = ds.getConnection()) {
            List<String> restantes = new ArrayList<>();
            for (String table : new String[]{"PRODUCTION_VARIABLE", "WEBHOOK_APPEL"}) {
                try (ResultSet rs = c.getMetaData().getImportedKeys(null, c.getSchema(), table)) {
                    while (rs.next()) {
                        String cible = rs.getString("PKTABLE_NAME");
                        if ("PRODUCTION".equalsIgnoreCase(cible) || "RUN".equalsIgnoreCase(cible)) {
                            restantes.add(table + "." + rs.getString("FKCOLUMN_NAME") + " -> " + cible);
                        }
                    }
                }
            }
            assertThat(restantes).isEmpty();
            // sanity : les colonnes existent toujours
            try (ResultSet rs = c.getMetaData().getColumns(null, c.getSchema(), "PRODUCTION_VARIABLE", "RUN_ID")) {
                assertThat(rs.next()).isTrue();
            }
        }
    }
}
