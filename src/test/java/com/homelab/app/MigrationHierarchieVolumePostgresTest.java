package com.homelab.app;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V18 à V21 sur un volume de production : 40 000 jobs, 200 applications (chaînes), 120 000 étapes, chaque job partagé par
 * 3 chaînes. Une migration lente est tuée par la sonde de vivacité du pod pendant le démarrage (le déploiement boucle) :
 * elle doit rester très en deçà d'une minute.
 */
class MigrationHierarchieVolumePostgresTest {

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void migrationRapideSurUnGrosVolume() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            var ds = pg.getPostgresDatabase();
            Flyway.configure().dataSource(ds).configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration").target("17").load().migrate();
            JdbcTemplate j = new JdbcTemplate(ds);
            j.update("insert into application (code, name) select 'A' || g, 'App ' || g from generate_series(1, 5) g");
            j.update("insert into chain (application_id, name) select (select min(id) from application) + (g % 5), 'C' || g "
                    + "from generate_series(1, 200) g");
            j.update("insert into job (application_id, name, type, task_payload, timeout_seconds, retry_count, retry_delay_seconds, enabled) "
                    + "select (select min(id) from application) + (g % 5), 'job-' || g, 'SHELL', 'echo ' || g, 60, 0, 10, true "
                    + "from generate_series(1, 40000) g");
            j.update("insert into chain_step (chain_id, job_id, name, order_hint, retired) "
                    + "select (select id from (select id, row_number() over (order by id) rn from chain) c where c.rn = ((jb.id * 7 + k * 13) % 200) + 1), "
                    + "jb.id, 's' || jb.id || '-' || k, 0, false from job jb cross join generate_series(1, 3) k");
            long t0 = System.nanoTime();
            Flyway.configure().dataSource(ds).configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration").load().migrate();
            long secondes = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0);
            System.out.println("DUREE-MIGRATION-V18-V21: " + secondes + " s");
            assertThat(j.queryForObject("select count(*) from job where chain_id is null", Long.class)).isZero();
            assertThat(j.queryForObject("select count(*) from job where copie_de is not null", Long.class)).isEqualTo(80000L);
            assertThat(secondes).isLessThan(60);
        }
    }
}
