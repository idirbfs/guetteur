package com.homelab.app.scheduler.limites;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V50 sur H2 (mode PostgreSQL) et sur un PostgreSQL embarqué. */
class MigrationLimiteProductionsTest {

    @Test
    void h2() {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:limite_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        verifier(ds);
    }

    @Test
    void postgres() throws Exception {
        try (EmbeddedPostgres pg = EmbeddedPostgres.builder().start()) {
            verifier(pg.getPostgresDatabase());
        }
    }

    private static void verifier(DataSource ds) {
        Flyway.configure().dataSource(ds).configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .locations("classpath:db/migration").target("49").load().migrate();
        JdbcTemplate j = new JdbcTemplate(ds);
        j.update("insert into environment (code) values ('E1')");
        long env = j.queryForObject("select id from environment where code='E1'", Long.class);
        j.update("insert into chain (name, environment_id) values ('existante', ?)", env);

        Flyway.configure().dataSource(ds).configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
                .locations("classpath:db/migration").load().migrate();

        assertThat(j.queryForObject("select plafond from limite_productions where portee='GLOBAL'", Integer.class)).isEqualTo(1);
        assertThat(j.queryForObject("select max_productions_simultanees from chain where name='existante'", Integer.class)).isEqualTo(1);
        long chain = j.queryForObject("select id from chain where name='existante'", Long.class);

        // une seule portée renseignée, un seul plafond par objet, bornes
        assertThatThrownBy(() -> j.update("insert into limite_productions (portee, environment_id, chain_id, plafond) values ('APPLICATION', ?, ?, 2)", env, chain))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("insert into limite_productions (portee, plafond) values ('GLOBAL', 2)"))
                .isInstanceOf(Exception.class);
        assertThatThrownBy(() -> j.update("insert into limite_productions (portee, chain_id, plafond) values ('APPLICATION', ?, 1001)", chain))
                .isInstanceOf(Exception.class);
        j.update("insert into limite_productions (portee, environment_id, plafond) values ('ENVIRONNEMENT', ?, 4)", env);
        j.update("insert into limite_productions (portee, chain_id, plafond) values ('APPLICATION', ?, 3)", chain);
        assertThatThrownBy(() -> j.update("insert into limite_productions (portee, chain_id, plafond) values ('APPLICATION', ?, 2)", chain))
                .isInstanceOf(Exception.class);

        // cascade : suppression de la chaîne puis de l'environnement
        j.update("delete from chain where id = ?", chain);
        assertThat(j.queryForObject("select count(*) from limite_productions where chain_id is not null", Integer.class)).isZero();
        j.update("delete from environment where id = ?", env);
        assertThat(j.queryForObject("select count(*) from limite_productions where environment_id is not null", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from limite_productions", Integer.class)).isEqualTo(1);
    }
}
