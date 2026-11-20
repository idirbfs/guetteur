package com.homelab.app;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Jeu de données des migrations V40 (audit et temps réel sans ancien regroupement) et V41 (variables sans portée
 * APPLICATION) : joue les migrations jusqu'à V39, charge des entrées d'audit de chaque forme de cible, des variables
 * d'ancien regroupement et des événements temps réel, migre, puis vérifie. Partagé par les tests H2 et PostgreSQL.
 */
final class MigrationAuditVariablesSupport {

    private MigrationAuditVariablesSupport() {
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
        flyway(ds, "39").migrate();
        JdbcTemplate j = new JdbcTemplate(ds);
        long[] ids = charger(j);
        flyway(ds, "41").migrate();
        verifier(j, ids);
    }

    /**
     * Volume de production (100 000 jobs, 100 000 entrées d'audit « job <id> ») : V40 doit joindre par la clé primaire.
     * La première version comparait {@code CAST(j.id AS VARCHAR)} et parcourait tous les jobs pour chaque ligne d'audit :
     * plus de 10 minutes, la sonde de démarrage tuait le pod en boucle.
     */
    static long migrerEnVolume(DataSource ds, int n) {
        flyway(ds, "39").migrate();
        JdbcTemplate j = new JdbcTemplate(ds);
        j.update("insert into application (code, name) values ('VOL', 'Volume')");
        long app = id(j, "select id from application where code = 'VOL'");
        long env = id(j, "select id from environment where code = '_OLD_'");
        j.update("insert into chain (application_id, environment_id, name) values (?, ?, 'vol')", app, env);
        long chaine = id(j, "select id from chain where name = 'vol'");
        j.update("insert into job (application_id, chain_id, name, type, task_payload, timeout_seconds, retry_count,"
                + " retry_delay_seconds, enabled) select ?, ?, 'job-' || g, 'SHELL', 'echo', 60, 0, 60, true"
                + " from generate_series(1, ?) g", app, chaine, n);
        j.update("insert into audit_log (ts, action, target, who, details, application_code)"
                + " select CURRENT_TIMESTAMP, 'VOL', 'job ' || id, 'test', 'd', 'VOL' from job", new Object[0]);
        j.update("analyze");
        long debut = System.nanoTime();
        flyway(ds, "40").migrate();
        long ms = (System.nanoTime() - debut) / 1_000_000;
        assertThat(j.queryForObject("select count(*) from audit_log where action = 'VOL' and chain_id = ?", Long.class, chaine))
                .isEqualTo(n);
        return ms;
    }

    private static void audit(JdbcTemplate j, String action, String cible, String ancienCode) {
        j.update("insert into audit_log (ts, action, target, who, details, application_code)"
                + " values (CURRENT_TIMESTAMP, ?, ?, 'test', ?, ?)", action, cible, "d-" + action, ancienCode);
    }

    /** @return {chaîne c1 (_OLD_), chaîne c2 (PROD), job j1, job orphelin} */
    private static long[] charger(JdbcTemplate j) {
        j.update("insert into environment (code, description) values ('PROD', 'production')");
        j.update("insert into environment (code, description) values ('RH', 'rh')");
        long prod = id(j, "select id from environment where code = 'PROD'");
        long ancien = id(j, "select id from environment where code = '_OLD_'");
        j.update("insert into application (code, name) values ('FIN', 'Finance')");
        j.update("insert into application (code, name) values ('RH', 'Ressources')");
        long fin = id(j, "select id from application where code = 'FIN'");
        long rh = id(j, "select id from application where code = 'RH'");

        String chaine = "insert into chain (application_id, environment_id, name) values (?, ?, ?)";
        j.update(chaine, fin, ancien, "c1");
        j.update(chaine, fin, prod, "c2");
        j.update(chaine, rh, ancien, "c3");
        long c1 = id(j, "select id from chain where name = 'c1'");
        long c2 = id(j, "select id from chain where name = 'c2'");

        String job = "insert into job (application_id, name, type, task_payload, timeout_seconds, retry_count,"
                + " retry_delay_seconds, enabled) values (?, ?, 'SHELL', 'echo', 60, 0, 60, true)";
        j.update(job, fin, "j1");
        j.update(job, fin, "orphelin");
        long j1 = id(j, "select id from job where name = 'j1'");
        long orphelin = id(j, "select id from job where name = 'orphelin'");
        j.update("update job set chain_id = ? where id = ?", c2, j1);

        j.update("insert into production (chain_id, date_production, status) values (?, DATE '2026-01-10', 'DONE_OK')", c2);
        j.update("insert into job_trigger (target_type, target_id, schedule_type) values ('CHAIN', ?, 'MANUAL')", c1);
        j.update("insert into job_trigger (target_type, target_id, schedule_type) values ('JOB', ?, 'MANUAL')", j1);
        j.update("insert into connexion (application_id, environment_id, name, type, host, secret_ref)"
                + " values (?, ?, 'cx', 'JDBC', 'h', 'FIN_PWD')", fin, prod);
        j.update("insert into ressource (environment_id, name, type, capacite, created_at, updated_at) values (?, 'r1', 'MUTEX', 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", prod);

        String var = "insert into variable (scope, scope_id, name, var_value, secret) values (?, ?, ?, ?, ?)";
        j.update(var, "APPLICATION", fin, "DB_URL", "jdbc:fin", false);
        j.update(var, "APPLICATION", fin, "TOKEN", "valeur-secrete-fin", true);
        j.update(var, "APPLICATION", rh, "DB_URL", "jdbc:rh", false);
        j.update(var, "CHAIN", c1, "DB_URL", "jdbc:surcharge", false);
        long vc = id(j, "select id from variable where scope = 'CHAIN' and scope_id = ?", c1);

        audit(j, "A_CHAINE", "chain " + c1, "FIN");
        audit(j, "A_JOB", "job " + j1, "FIN");
        audit(j, "A_JOB_ORPHELIN", "job " + orphelin, "FIN");
        audit(j, "A_PRODUCTION", "production " + id(j, "select id from production where chain_id = ?", c2), null);
        audit(j, "A_DECL_CHAINE", "trigger " + id(j, "select id from job_trigger where target_type = 'CHAIN'"), null);
        audit(j, "A_DECL_JOB", "trigger " + id(j, "select id from job_trigger where target_type = 'JOB'"), null);
        audit(j, "A_VARIABLE", "variable " + vc, null);
        audit(j, "A_CONNEXION", "connexion " + id(j, "select id from connexion where name = 'cx'"), "FIN");
        audit(j, "A_RESSOURCE", "ressource " + id(j, "select id from ressource where name = 'r1'"), null);
        audit(j, "A_ENV_ID", "environment " + prod, null);
        audit(j, "A_ENV_CODE", "environment _OLD_", null);
        audit(j, "A_CHAINE_SUPPRIMEE", "chain 987654", "RH");
        audit(j, "A_AGENT", "agent x", null);
        audit(j, "A_CIBLE_ILLISIBLE", "chain abc", "ZZZ");
        j.update("insert into realtime_event (origin, type, chain_id, status, application_code, created_at, environment_code)"
                + " values ('o', 'CHAIN_UPDATED', ?, null, 'FIN', CURRENT_TIMESTAMP, 'PROD')", c2);
        return new long[]{c1, c2, j1, orphelin};
    }

    private static Map<String, Object> ligne(JdbcTemplate j, String action) {
        return j.queryForMap("select environment_code, chain_id from audit_log where action = ?", action);
    }

    private static void attendu(JdbcTemplate j, String action, String env, Long chaine) {
        Map<String, Object> l = ligne(j, action);
        assertThat(l.get("ENVIRONMENT_CODE")).as(action + " environnement").isEqualTo(env);
        assertThat(l.get("CHAIN_ID") == null ? null : ((Number) l.get("CHAIN_ID")).longValue()).as(action + " chaîne").isEqualTo(chaine);
    }

    private static void verifier(JdbcTemplate j, long[] ids) {
        long c1 = ids[0];
        long c2 = ids[1];
        // audit : chaîne et environnement résolus d'après la cible
        attendu(j, "A_CHAINE", "_OLD_", c1);
        attendu(j, "A_JOB", "PROD", c2);
        attendu(j, "A_PRODUCTION", "PROD", c2);
        attendu(j, "A_DECL_CHAINE", "_OLD_", c1);
        attendu(j, "A_DECL_JOB", "PROD", c2);
        attendu(j, "A_VARIABLE", "_OLD_", c1);
        attendu(j, "A_CONNEXION", "PROD", null);
        attendu(j, "A_RESSOURCE", "PROD", null);
        attendu(j, "A_ENV_ID", "PROD", null);
        attendu(j, "A_ENV_CODE", "_OLD_", null);
        // job sans chaîne : repli sur l'ancien code (pas d'environnement FIN : _OLD_)
        attendu(j, "A_JOB_ORPHELIN", "_OLD_", null);
        // chaîne supprimée : l'identifiant reste, repli de l'environnement sur l'ancien code (RH existe)
        attendu(j, "A_CHAINE_SUPPRIMEE", "RH", 987654L);
        // sans rien de résoluble : global
        attendu(j, "A_AGENT", null, null);
        attendu(j, "A_CIBLE_ILLISIBLE", "_OLD_", null);

        // colonnes supprimées
        assertThat(j.queryForObject("select count(*) from information_schema.columns where lower(table_name) = 'audit_log'"
                + " and lower(column_name) = 'application_code'", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from information_schema.columns where lower(table_name) = 'realtime_event'"
                + " and lower(column_name) = 'application_code'", Integer.class)).isZero();
        assertThat(j.queryForObject("select environment_code from realtime_event", String.class)).isEqualTo("PROD");

        // V41 : plus de portée APPLICATION ; copies par chaîne sans écraser la valeur de la chaîne
        assertThat(j.queryForObject("select count(*) from variable where scope = 'APPLICATION'", Integer.class)).isZero();
        long c3 = id(j, "select id from chain where name = 'c3'");
        Map<Long, Map<String, String>> parChaine = new java.util.HashMap<>();
        for (Map<String, Object> v : j.queryForList("select scope_id, name, var_value from variable where scope = 'CHAIN'")) {
            parChaine.computeIfAbsent(((Number) v.get("SCOPE_ID")).longValue(), k -> new java.util.HashMap<>())
                    .put((String) v.get("NAME"), (String) v.get("VAR_VALUE"));
        }
        assertThat(parChaine.get(c1)).containsEntry("DB_URL", "jdbc:surcharge").containsEntry("TOKEN", "valeur-secrete-fin");
        assertThat(parChaine.get(c2)).containsEntry("DB_URL", "jdbc:fin").containsEntry("TOKEN", "valeur-secrete-fin");
        assertThat(parChaine.get(c3)).containsOnlyKeys("DB_URL").containsEntry("DB_URL", "jdbc:rh");
        List<Boolean> secrets = j.queryForList("select secret from variable where scope = 'CHAIN' and name = 'TOKEN'", Boolean.class);
        assertThat(secrets).hasSize(2).containsOnly(true);
    }
}
