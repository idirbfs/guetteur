package com.homelab.app;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Jeu de données représentatif de la production avant V20/V21 et vérifications de l'état après migration.
 * Partagé par le test H2 et le test PostgreSQL embarqué : le SQL doit donner le même résultat sur les deux.
 */
final class MigrationHierarchieSupport {

    private MigrationHierarchieSupport() {
    }

    /** Joue les migrations jusqu'à V17 (schéma de production avant la hiérarchie), charge le jeu de données, puis migre au plus récent. */
    static JdbcTemplate migrerAvecDonnees(DataSource ds) {
        Flyway.configure().dataSource(ds).configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration").target("17").load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        charger(jdbc);
        Flyway.configure().dataSource(ds).configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration").load().migrate();
        return jdbc;
    }

    static long id(JdbcTemplate jdbc, String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private static void charger(JdbcTemplate j) {
        j.update("insert into environment (code, description) values ('PROD', 'existant')");
        for (String code : new String[]{"FIN", "RH", "VIDE"}) {
            j.update("insert into application (code, name) values (?, ?)", code, "App " + code);
        }
        long fin = id(j, "select id from application where code='FIN'");
        long rh = id(j, "select id from application where code='RH'");

        // jobs : partagé (3 chaînes), propres, deux de même nom dans une chaîne, orphelins
        String ins = "insert into job (application_id, name, description, type, task_payload, timeout_seconds, retry_count,"
                + " retry_delay_seconds, enabled) values (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        j.update(ins, fin, "extract", "partagé", "SHELL", "echo extract", 120, 3, 30, true);
        j.update(ins, fin, "load", null, "SHELL", "echo load", 3600, 0, 60, false);
        j.update(ins, rh, "extract", "autre job de même nom", "HTTP", "{\"url\":\"http://x\"}", 3600, 0, 60, true);
        j.update(ins, fin, "orphelin1", null, "SHELL", "echo o1", 3600, 0, 60, true);
        j.update(ins, rh, "orphelin2", null, "SHELL", "echo o2", 3600, 0, 60, true);
        long extract = id(j, "select id from job where name='extract' and application_id=?", fin);
        long load = id(j, "select id from job where name='load'");
        long extractRh = id(j, "select id from job where name='extract' and application_id=?", rh);

        // chaînes : deux « Nuit » (FIN et RH), une « Mensuelle » (FIN)
        j.update("insert into chain (application_id, name, description) values (?, 'Nuit', 'nuit fin')", fin);
        j.update("insert into chain (application_id, name, description) values (?, 'Nuit', 'nuit rh')", rh);
        j.update("insert into chain (application_id, name, description) values (?, 'Mensuelle', null)", fin);
        long nuitFin = id(j, "select id from chain where description='nuit fin'");
        long nuitRh = id(j, "select id from chain where description='nuit rh'");
        long mens = id(j, "select id from chain where name='Mensuelle'");

        String step = "insert into chain_step (chain_id, job_id, name, order_hint, retired) values (?, ?, ?, ?, ?)";
        j.update(step, nuitFin, extract, "s-extract", 1, false);
        j.update(step, nuitFin, load, "s-load", 2, false);
        j.update(step, nuitFin, extractRh, "s-extract-rh", 3, false); // 2 jobs « extract » dans la même chaîne
        j.update(step, nuitRh, extract, "s-extract", 1, false);
        j.update(step, mens, extract, "s-extract-retiree", 1, true); // étape retirée : compte aussi
        long sExtract = id(j, "select id from chain_step where chain_id=? and name='s-extract'", nuitFin);
        long sLoad = id(j, "select id from chain_step where name='s-load'");
        j.update("insert into chain_dependency (chain_step_id, depends_on_step_id) values (?, ?)", sLoad, sExtract);

        // historique : production + runs sur le job partagé ; version de conception
        j.update("update chain set version = 2 where id = ?", nuitFin);
        j.update("insert into chain_version (chain_id, numero, snapshot, who) values (?, 1, '{\"v\":1}', 'a')", nuitFin);
        j.update("insert into chain_version (chain_id, numero, snapshot, who) values (?, 2, '{\"v\":2}', 'a')", nuitFin);
        j.update("insert into production (chain_id, date_production, status) values (?, DATE '2026-01-10', 'DONE_OK')", nuitRh);
        j.update("insert into production (chain_id, date_production, status) values (?, DATE '2026-01-11', 'DONE_KO')", nuitRh);
        long prod = id(j, "select id from production where date_production = DATE '2026-01-11'");
        long sExtractRh = id(j, "select id from chain_step where chain_id=? and name='s-extract'", nuitRh);
        j.update("insert into run (production_id, chain_step_id, job_id, status, attempt, details) values (?, ?, ?, 'DONE_OK', 0, 'ok')", prod, sExtractRh, extract);

        // variables : application FIN (une surchargée par la chaîne, un secret), application RH
        String var = "insert into variable (scope, scope_id, name, var_value, secret) values (?, ?, ?, ?, ?)";
        j.update(var, "APPLICATION", fin, "DB_URL", "jdbc:fin", false);
        j.update(var, "APPLICATION", fin, "TOKEN", "valeur-secrete-fin", true);
        j.update(var, "APPLICATION", rh, "DB_URL", "jdbc:rh", false);
        j.update(var, "CHAIN", nuitFin, "DB_URL", "jdbc:surcharge", false);

        // calendriers, connexions, déclencheurs (CHAIN et JOB)
        j.update("insert into calendar (application_id, name) values (?, 'ouvres')", fin);
        j.update("insert into connexion (application_id, name, type, host, secret_ref) values (?, 'base', 'JDBC', 'h', 'FIN_PWD')", fin);
        j.update("insert into job_trigger (target_type, target_id, schedule_type, cron_expression) values ('CHAIN', ?, 'CRON', '0 0 1 * * *')", nuitFin);
        j.update("insert into job_trigger (target_type, target_id, schedule_type) values ('JOB', ?, 'MANUAL')", extract);
    }

    static void verifier(JdbcTemplate j) {
        long ancien = id(j, "select id from environment where code='_OLD_'");
        assertThat(j.queryForObject("select count(*) from environment where code='PROD'", Integer.class)).isEqualTo(1);

        // chaînes : toutes dans _OLD_, doublon de nom résolu (V20) ; V44 retire groupe et application_id, puis la table application
        assertThat(j.queryForObject("select count(*) from chain where environment_id <> ?", Integer.class, ancien)).isZero();
        List<Map<String, Object>> chaines = j.queryForList("select name, description from chain order by id");
        assertThat(j.queryForObject("select count(*) from information_schema.columns where lower(table_name) = 'chain'"
                + " and lower(column_name) in ('groupe', 'application_id')", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from information_schema.tables where lower(table_name) = 'application'",
                Integer.class)).isZero();
        assertThat(chaines).extracting(m -> m.get("name")).containsExactly("Nuit", "Nuit (RH)", "Mensuelle");
        assertThat(j.queryForObject("select count(*) from chain where env_x is not null", Integer.class)).isZero();

        // jobs : 5 d'origine + copies. extract (FIN) : 3 chaînes -> 2 copies ; extract RH : 1 chaîne ; load : 1.
        long nuitFin = id(j, "select id from chain where description='nuit fin'");
        long nuitRh = id(j, "select id from chain where description='nuit rh'");
        long mens = id(j, "select id from chain where name='Mensuelle'");
        // (V43 supprime ensuite les deux orphelins sans étape ni run : 7 - 2)
        assertThat(j.queryForObject("select count(*) from job", Integer.class)).isEqualTo(5);
        assertThat(j.queryForObject("select count(*) from job where copie_de is not null", Integer.class)).isEqualTo(2);
        // l'original reste à la chaîne de plus petit id, les runs n'ont pas bougé
        long extractOrigine = id(j, "select id from job where copie_de is null and chain_id=? and description='partagé'", nuitFin);
        assertThat(j.queryForObject("select job_id from run", Long.class)).isEqualTo(extractOrigine);
        // chaque étape pointe un job de SA chaîne, avec les mêmes champs que l'origine
        assertThat(j.queryForObject("select count(*) from chain_step s join job jb on jb.id = s.job_id where jb.chain_id <> s.chain_id",
                Integer.class)).isZero();
        Map<String, Object> copie = j.queryForMap("select * from job where chain_id=? and copie_de is not null and description='partagé'", nuitRh);
        assertThat(copie).containsEntry("TASK_PAYLOAD", "echo extract").containsEntry("TIMEOUT_SECONDS", 120)
                .containsEntry("RETRY_COUNT", 3).containsEntry("TYPE", "SHELL").containsEntry("COPIE_DE", extractOrigine);
        assertThat(j.queryForObject("select count(*) from job where chain_id=? and copie_de is not null", Integer.class, mens)).isEqualTo(1);
        long sRetiree = id(j, "select job_id from chain_step where name='s-extract-retiree'");
        assertThat(j.queryForObject("select chain_id from job where id=?", Long.class, sRetiree)).isEqualTo(mens);
        // nom unique par chaîne : les deux « extract » de la chaîne nuit fin sont distingués
        assertThat(j.queryForList("select name from job where chain_id=? order by id", String.class, nuitFin))
                .containsExactly("extract", "load", "extract (Nuit)");
        assertThat(j.queryForObject("select count(*) from (select chain_id, name from job where chain_id is not null"
                + " group by chain_id, name having count(*) > 1) t", Integer.class)).isZero();
        // orphelins : V21 les conservait sans propriétaire, V43 (chain_id obligatoire) supprime ceux sans étape ni run
        assertThat(j.queryForObject("select count(*) from job where chain_id is null", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from job where name like 'orphelin%'", Integer.class)).isZero();

        // variables : copiées par chaîne, surcharge conservée, anciennes supprimées
        assertThat(j.queryForObject("select var_value from variable where scope='CHAIN' and scope_id=? and name='DB_URL'", String.class, nuitFin))
                .isEqualTo("jdbc:surcharge");
        assertThat(j.queryForObject("select var_value from variable where scope='CHAIN' and scope_id=? and name='DB_URL'", String.class, nuitRh))
                .isEqualTo("jdbc:rh");
        assertThat(j.queryForObject("select var_value from variable where scope='CHAIN' and scope_id=? and name='TOKEN'", String.class, mens))
                .isEqualTo("valeur-secrete-fin");
        assertThat(j.queryForObject("select secret from variable where scope='CHAIN' and scope_id=? and name='TOKEN'", Boolean.class, mens)).isTrue();
        // (V41 supprime ensuite les lignes de portée APPLICATION, déjà copiées)
        assertThat(j.queryForObject("select count(*) from variable where scope='APPLICATION'", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from variable where scope='CHAIN'", Integer.class)).isEqualTo(5);
        // surcharge existante + TOKEN (nuit fin) + DB_URL et TOKEN (mensuelle) + DB_URL RH (nuit rh)

        // calendriers / connexions rattachés à _OLD_ (V42 : application_id supprimée, code de l'ancien regroupement gardé en préfixe de secret)
        assertThat(j.queryForObject("select environment_id from calendar", Long.class)).isEqualTo(ancien);
        Map<String, Object> cx = j.queryForMap("select environment_id, prefixe_secret_herite, secret_ref from connexion");
        assertThat(cx.get("ENVIRONMENT_ID")).isEqualTo(ancien);
        assertThat(cx.get("PREFIXE_SECRET_HERITE")).isEqualTo("FIN"); // V42 : l'ancien regroupement devient préfixe hérité
        assertThat(cx.get("SECRET_REF")).isEqualTo("FIN_PWD");

        // versions de conception, productions, déclencheurs (dont JOB) intacts
        assertThat(j.queryForList("select numero from chain_version where chain_id=? order by numero", Long.class, nuitFin)).containsExactly(1L, 2L);
        assertThat(j.queryForObject("select snapshot from chain_version where numero=2", String.class)).isEqualTo("{\"v\":2}");
        assertThat(j.queryForObject("select version from chain where id=?", Long.class, nuitFin)).isEqualTo(2L);
        assertThat(j.queryForObject("select count(*) from production", Integer.class)).isEqualTo(2);
        assertThat(j.queryForObject("select count(*) from job_trigger where target_type='JOB'", Integer.class)).isEqualTo(1);
        assertThat(j.queryForObject("select count(*) from chain_dependency", Integer.class)).isEqualTo(1);

        // audit : trace sans valeur secrète
        List<String> actions = j.queryForList("select action from audit_log where action like 'MIGRATION_%' order by id", String.class);
        assertThat(actions).containsExactly("MIGRATION_ENVIRONNEMENTS", "MIGRATION_JOBS_PROPRES", "MIGRATION_JOBS_ORPHELINS",
                "MIGRATION_SANS_REGROUPEMENT");
        assertThat(j.queryForList("select details from audit_log where action like 'MIGRATION_%'", String.class))
                .noneMatch(d -> d.contains("valeur-secrete") || d.contains("echo "));

        // plus aucun doublon de nom dans un environnement (l'unicité est ensuite appliquée par l'API) et NOT NULL
        assertThat(j.queryForObject("select count(*) from (select environment_id, name from chain"
                + " group by environment_id, name having count(*) > 1) t", Integer.class)).isZero();
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class, () ->
                j.update("insert into chain (application_id, name) values (?, 'sans-env')", id(j, "select id from application where code='FIN'")));
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.dao.DataAccessException.class, () ->
                j.update("update chain set env_x = 5 where id = ?", nuitFin)); // x sans y
    }
}
