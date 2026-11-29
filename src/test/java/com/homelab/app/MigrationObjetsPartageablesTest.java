package com.homelab.app;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * V55 (#281) sur une base remplie (H2, MODE=PostgreSQL) : homonymes entre environnements renommés {@code <ENV>_<nom>}
 * (connexion, calendrier, ressource, ressource insensible à la casse), payload des jobs réécrit, noms uniques restés
 * intacts, propriétaire facultatif, unicité globale, tables de partage, audit.
 */
class MigrationObjetsPartageablesTest {

    private static Flyway flyway(DriverManagerDataSource ds, String cible) {
        var conf = Flyway.configure().dataSource(ds)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration");
        if (cible != null) {
            conf.target(cible);
        }
        return conf.load();
    }

    private static long id(JdbcTemplate j, String sql, Object... args) {
        return j.queryForObject(sql, Long.class, args);
    }

    @Test
    void homonymesRenommesPayloadsReecritsEtProprietaireFacultatif() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:migration_objets_partageables;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
        flyway(ds, "54").migrate();
        JdbcTemplate j = new JdbcTemplate(ds);

        j.update("insert into environment (code) values ('ENVA')");
        j.update("insert into environment (code) values ('ENVB')");
        long a = id(j, "select id from environment where code = 'ENVA'");
        long b = id(j, "select id from environment where code = 'ENVB'");
        for (long env : new long[]{a, b}) {
            j.update("insert into connexion (environment_id, name, type, created_at, updated_at) values (?, 'prod', 'SSH', "
                    + "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", env);
            j.update("insert into calendar (environment_id, name, kind) values (?, 'ouvres', 'STANDARD')", env);
        }
        j.update("insert into connexion (environment_id, name, type, created_at, updated_at) values (?, 'seule', 'SSH', "
                + "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", a);
        String ressource = "insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, updated_at) "
                + "values (?, ?, 'MUTEX', 1, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)";
        j.update(ressource, a, "Pool");
        j.update(ressource, b, "pool"); // seule la casse diffère : homonyme aussi
        j.update(ressource, a, "isolee");

        for (long env : new long[]{a, b}) {
            j.update("insert into chain (environment_id, name) values (?, 'c')", env);
            long chaine = id(j, "select id from chain where environment_id = ? and name = 'c'", env);
            j.update("insert into job (name, type, task_payload, timeout_seconds, retry_count, retry_delay_seconds, enabled, "
                    + "propager_erreur, chain_id, priorite) values ('requete', 'SQL_SCRIPT', ?, 60, 0, 10, true, true, ?, 0)",
                    "{\"connexion\":\"prod\",\"script\":\"select 1\"}", chaine);
        }
        j.update("update job set task_payload = '{\"connexion\":\"seule\"}' where chain_id = "
                + "(select id from chain where environment_id = " + a + ")");

        flyway(ds, null).migrate();

        assertThat(j.queryForList("select name from connexion order by name", String.class))
                .containsExactly("ENVA_prod", "ENVB_prod", "seule");
        assertThat(j.queryForList("select name from calendar order by name", String.class))
                .containsExactly("ENVA_ouvres", "ENVB_ouvres");
        assertThat(j.queryForList("select name from ressource order by name", String.class))
                .containsExactly("ENVA_Pool", "ENVB_pool", "isolee");
        // le job de l'environnement A désignait « prod » puis « seule » (réécrit en test) : « seule » est intact ;
        // celui de B suit le renommage de sa connexion
        assertThat(j.queryForObject("select task_payload from job where chain_id = "
                + "(select id from chain where environment_id = " + b + ")", String.class))
                .contains("\"connexion\":\"ENVB_prod\"").contains("\"script\":\"select 1\"");
        assertThat(j.queryForObject("select task_payload from job where chain_id = "
                + "(select id from chain where environment_id = " + a + ")", String.class)).contains("\"connexion\":\"seule\"");
        List<String> audit = j.queryForList("select details from audit_log where action = 'MIGRATION_OBJETS_PARTAGEABLES'",
                String.class);
        assertThat(audit).hasSize(2).anyMatch(d -> d.contains("« prod » -> « ENVA_prod »"));

        // propriétaire facultatif, nom unique globalement, tables de partage
        j.update("insert into connexion (environment_id, name, type, created_at, updated_at) values (NULL, 'globale', 'SSH', "
                + "CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
        assertThatThrownBy(() -> j.update("insert into connexion (environment_id, name, type, created_at, updated_at) values "
                + "(NULL, 'seule', 'SSH', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> j.update("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, "
                + "updated_at) values (NULL, 'isolee', 'MUTEX', 1, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)"))
                .isInstanceOf(DataIntegrityViolationException.class);
        long globale = id(j, "select id from connexion where name = 'globale'");
        j.update("insert into environment (code) values ('ENVC')");
        long c = id(j, "select id from environment where code = 'ENVC'");
        j.update("insert into connexion_partage (connexion_id, environment_id) values (?, ?)", globale, a);
        j.update("insert into connexion_partage (connexion_id, environment_id) values (?, ?)", globale, c);
        j.update("delete from environment where id = ?", c); // un environnement supprimé quitte la liste de partage
        assertThat(j.queryForList("select environment_id from connexion_partage where connexion_id = ?", Long.class, globale))
                .containsExactly(a);
        j.update("delete from connexion where id = ?", globale); // et la suppression de l'objet vide sa liste
        assertThat(j.queryForObject("select count(*) from connexion_partage", Long.class)).isZero();
    }
}
