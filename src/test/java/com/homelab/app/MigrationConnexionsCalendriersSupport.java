package com.homelab.app;

import org.flywaydb.core.Flyway;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Jeu de données de la migration V42 (connexions et calendriers par environnement) : joue les migrations jusqu'à V41,
 * charge des doublons de noms entre anciens regroupements, des payloads de jobs et des calendriers, migre, vérifie.
 * Partagé par les tests H2 et PostgreSQL.
 */
final class MigrationConnexionsCalendriersSupport {

    private MigrationConnexionsCalendriersSupport() {
    }

    private static Flyway flyway(DataSource ds, String cible) {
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

    static void migrerEtVerifier(DataSource ds) {
        flyway(ds, "41").migrate();
        JdbcTemplate j = new JdbcTemplate(ds);

        j.update("insert into environment (code, description) values ('EXT', 'externe')");
        j.update("insert into application (code, name) values ('FIN', 'Finance')");
        j.update("insert into application (code, name) values ('RH', 'Ressources')");
        j.update("insert into application (code, name) values ('EXT', 'Externe')");
        long fin = id(j, "select id from application where code = 'FIN'");
        long rh = id(j, "select id from application where code = 'RH'");
        long ext = id(j, "select id from application where code = 'EXT'");
        long ancien = id(j, "select id from environment where code = '_OLD_'");
        long envExt = id(j, "select id from environment where code = 'EXT'");

        String chaine = "insert into chain (application_id, environment_id, name) values (?, ?, ?)";
        j.update(chaine, fin, ancien, "c1");
        j.update(chaine, rh, ancien, "c2");
        long c1 = id(j, "select id from chain where name = 'c1'");
        long c2 = id(j, "select id from chain where name = 'c2'");
        // chaîne déjà déplacée dans un autre environnement que celui de ses connexions
        j.update(chaine, fin, envExt, "c3");
        long c3 = id(j, "select id from chain where name = 'c3'");

        // connexions : environnement nul (écrans hérités) ; FIN et RH relèvent de _OLD_ (pas d'environnement de même code)
        String cx = "insert into connexion (application_id, environment_id, name, type, host, secret_ref) values (?, ?, ?, 'JDBC', 'h', ?)";
        j.update(cx, fin, null, "base", "FIN_PWD");
        j.update(cx, rh, null, "base", "RH_PWD");
        j.update(cx, rh, ancien, "base (RH)", null);
        j.update(cx, ext, null, "base", "EXT_PWD");
        j.update(cx, fin, null, "unique", "FIN_UNIQUE_PWD");
        long a = id(j, "select id from connexion where application_id = ? and name = 'base'", fin);
        long b = id(j, "select id from connexion where application_id = ? and name = 'base'", rh);
        long cc = id(j, "select id from connexion where name = 'base (RH)'");
        long d = id(j, "select id from connexion where application_id = ?", ext);

        String cal = "insert into calendar (application_id, environment_id, name, kind) values (?, ?, ?, 'STANDARD')";
        j.update(cal, fin, null, "ouvres");
        j.update(cal, rh, null, "ouvres");
        j.update(cal, ext, null, "ouvres");
        long cal2 = id(j, "select id from calendar where application_id = ? and name = 'ouvres'", rh);

        String job = "insert into job (application_id, name, type, task_payload, timeout_seconds, retry_count,"
                + " retry_delay_seconds, enabled, chain_id) values (?, ?, ?, ?, 60, 0, 60, true, ?)";
        String payload = "{\"connexion\":\"base\",\"sql\":\"SELECT 1\"}";
        j.update(job, rh, "j-rh", "SQL_SCRIPT", payload, c2);                    // chaîne de RH : réécrit
        j.update(job, fin, "j-fin", "SQL_SCRIPT", payload, c1);                  // chaîne de FIN : garde « base »
        j.update(job, rh, "j-shell", "SHELL", payload, c2);                      // type sans connexion : intact
        j.update(job, rh, "j-heritage", "SSH", "{\"connexion\":\"base\",\"command\":\"ls\"}", null); // sans chaîne : ancien regroupement
        j.update(job, rh, "j-illisible", "SQL_SCRIPT", "pas du json", c2);       // non JSON : intact
        j.update(job, rh, "j-autre", "SQL_SCRIPT", "{\"connexion\":\"autre\",\"sql\":\"x\"}", c2); // autre nom : intact

        j.update(job, fin, "j-cross", "SQL_SCRIPT", payload, c3);                // chaîne de EXT : nom pris (EXT) -> copie renommée
        j.update(job, fin, "j-cross2", "SQL_SCRIPT", "{\"connexion\":\"unique\",\"sql\":\"x\"}", c3); // copie sans conflit

        flyway(ds, "42").migrate(); // V43 supprime ensuite le job sans propriétaire ni étape (j-heritage)

        // 1. environnements
        assertThat(id(j, "select environment_id from connexion where id = ?", a)).isEqualTo(ancien);
        assertThat(id(j, "select environment_id from connexion where id = ?", b)).isEqualTo(ancien);
        assertThat(id(j, "select environment_id from connexion where id = ?", d)).isEqualTo(envExt);
        // 2. doublons : le plus petit id garde le nom ; « base (RH) » est déjà pris : repli sur « #id »
        assertThat(j.queryForObject("select name from connexion where id = ?", String.class, a)).isEqualTo("base");
        assertThat(j.queryForObject("select name from connexion where id = ?", String.class, b)).isEqualTo("base #" + b);
        assertThat(j.queryForObject("select name from connexion where id = ?", String.class, cc)).isEqualTo("base (RH)");
        assertThat(j.queryForObject("select name from connexion where id = ?", String.class, d)).isEqualTo("base");
        assertThat(j.queryForObject("select name from calendar where id = ?", String.class, cal2)).isEqualTo("ouvres (RH)");
        // réécriture du seul champ « connexion », seulement pour les jobs de l'ancien regroupement renommé
        assertThat(payload(j, "j-rh")).contains("\"connexion\":\"base #" + b + "\"").contains("\"sql\":\"SELECT 1\"");
        assertThat(payload(j, "j-heritage")).contains("\"connexion\":\"base #" + b + "\"").contains("\"command\":\"ls\"");
        assertThat(payload(j, "j-fin")).isEqualTo(payload);
        assertThat(payload(j, "j-shell")).isEqualTo(payload);
        assertThat(payload(j, "j-illisible")).isEqualTo("pas du json");
        assertThat(payload(j, "j-autre")).contains("\"connexion\":\"autre\"");
        // chaîne d'un autre environnement : la connexion est copiée dans cet environnement (même secret_ref, même préfixe)
        assertThat(id(j, "select count(*) from connexion where environment_id = ? and name = 'base (FIN)'"
                + " and secret_ref = 'FIN_PWD' and prefixe_secret_herite = 'FIN'", envExt)).isEqualTo(1);
        assertThat(id(j, "select count(*) from connexion where environment_id = ? and name = 'base'"
                + " and secret_ref = 'EXT_PWD'", envExt)).isEqualTo(1);
        assertThat(id(j, "select count(*) from connexion where environment_id = ? and name = 'unique'"
                + " and secret_ref = 'FIN_UNIQUE_PWD' and prefixe_secret_herite = 'FIN'", envExt)).isEqualTo(1);
        assertThat(id(j, "select count(*) from connexion where environment_id = ? and name = 'unique'", ancien)).isEqualTo(1);
        assertThat(payload(j, "j-cross")).contains("\"connexion\":\"base (FIN)\"").contains("\"sql\":\"SELECT 1\"");
        assertThat(payload(j, "j-cross2")).contains("\"connexion\":\"unique\"");
        // 3. préfixe hérité
        assertThat(j.queryForObject("select prefixe_secret_herite from connexion where id = ?", String.class, a)).isEqualTo("FIN");
        assertThat(j.queryForObject("select prefixe_secret_herite from connexion where id = ?", String.class, b)).isEqualTo("RH");
        assertThat(j.queryForObject("select prefixe_secret_herite from connexion where id = ?", String.class, d)).isEqualTo("EXT");
        // 4. schéma : plus d'application_id, NOT NULL, unicité (environnement, nom)
        for (String table : List.of("connexion", "calendar")) {
            assertThat(j.queryForList("select column_name from information_schema.columns where lower(table_name) = ?"
                    + " and lower(column_name) = 'application_id'", table)).isEmpty();
        }
        assertThatThrownBy(() -> j.update("insert into connexion (name, type) values ('sans-env', 'JDBC')"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> j.update("insert into connexion (environment_id, name, type) values (?, 'base', 'JDBC')", ancien))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> j.update("insert into calendar (environment_id, name, kind) values (?, 'ouvres', 'STANDARD')", ancien))
                .isInstanceOf(DataAccessException.class);
        // 5. audit : noms seulement, ni payload ni secret
        List<String> audits = j.queryForList("select details from audit_log where action = 'MIGRATION_SANS_REGROUPEMENT'"
                + " and who = 'migration V42'", String.class);
        assertThat(audits).hasSize(2);
        assertThat(audits).anySatisfy(a1 -> assertThat(a1).contains("base #" + b).contains("ouvres (RH)")
                .doesNotContain("RH_PWD").doesNotContain("SELECT"));
        assertThat(audits).anySatisfy(a1 -> assertThat(a1).contains("« base » copiée").contains("« unique » copiée")
                .contains("base (FIN)").doesNotContain("FIN_PWD"));
        assertThat(j.queryForList("select target from audit_log where who = 'migration V42'", String.class))
                .containsExactlyInAnyOrder("environment " + ancien, "environment " + envExt);
    }

    private static String payload(JdbcTemplate j, String nom) {
        return j.queryForObject("select task_payload from job where name = ?", String.class, nom);
    }
}
