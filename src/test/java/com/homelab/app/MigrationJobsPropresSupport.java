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
 * Jeu de données de la migration V43 (jobs propres et obligatoires) : joue les migrations jusqu'à V42, charge des jobs
 * sans propriétaire utilisés (par une ou plusieurs chaînes), un job partagé après V21, des orphelins avec et sans run,
 * migre, vérifie. Partagé par les tests H2 et PostgreSQL.
 */
final class MigrationJobsPropresSupport {

    private MigrationJobsPropresSupport() {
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
        flyway(ds, "42").migrate();
        JdbcTemplate j = new JdbcTemplate(ds);

        j.update("insert into application (code, name) values ('FIN', 'Finance')");
        long fin = id(j, "select id from application where code = 'FIN'");
        long env = id(j, "select id from environment where code = '_OLD_'");
        String chaine = "insert into chain (application_id, environment_id, name) values (?, ?, ?)";
        j.update(chaine, fin, env, "c1");
        j.update(chaine, fin, env, "c2");
        j.update(chaine, fin, env, "c3");
        long c1 = id(j, "select id from chain where name = 'c1'");
        long c2 = id(j, "select id from chain where name = 'c2'");
        long c3 = id(j, "select id from chain where name = 'c3'");
        j.update("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, updated_at)"
                + " values (?, 'pool', 'QUOTA', 5, 3600, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", env);
        long pool = id(j, "select id from ressource where name = 'pool'");

        String job = "insert into job (application_id, name, description, type, task_payload, timeout_seconds, retry_count,"
                + " retry_delay_seconds, enabled, priorite, sorties, chain_id) values (?, ?, ?, 'SHELL', ?, 77, 2, 33, true, 9, 'X=a', ?)";
        j.update(job, fin, "sub-nom", "d", "x", c1);
        j.update("update job set type = 'SUB_CHAIN', task_payload = ? where name = 'sub-nom'",
                "{\"chain\":\"c2\",\"application\":\"FIN\",\"offsetDays\":-1}");
        j.update(job, fin, "sub-inconnu", "d", "x", c1);
        j.update("update job set type = 'SUB_CHAIN', task_payload = ? where name = 'sub-inconnu'",
                "{\"chain\":\"nexistepas\",\"application\":\"FIN\"}");
        j.update(job, fin, "partage-null", "d", "echo partage", null);      // sans propriétaire, utilisé par c2 et c3
        j.update(job, fin, "propre", "d", "echo propre", c1);               // propre à c1
        j.update(job, fin, "partage-post", "d", "echo post", c1);           // propriétaire c1, utilisé aussi par c2
        j.update(job, fin, "retire", "d", "echo retire", null);             // sans propriétaire, étape retirée de c3
        j.update(job, fin, "propre", "d", "echo conflit", null);            // sans propriétaire, utilisé par c1 (nom déjà pris)
        j.update(job, fin, "orphelin-supprime", "d", "echo o1", null);      // ni étape ni run
        j.update(job, fin, "orphelin-run", "d", "echo o2", null);           // ni étape, mais un run (production de c2)
        long partageNull = id(j, "select id from job where name = 'partage-null'");
        long propre = id(j, "select id from job where name = 'propre' and chain_id = ?", c1);
        long partagePost = id(j, "select id from job where name = 'partage-post'");
        long retire = id(j, "select id from job where name = 'retire'");
        long conflit = id(j, "select id from job where task_payload = 'echo conflit'");
        long supprime = id(j, "select id from job where name = 'orphelin-supprime'");
        long orphelinRun = id(j, "select id from job where name = 'orphelin-run'");
        j.update("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 2)", partageNull, pool);
        j.update("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 1)", supprime, pool);
        j.update("insert into job_trigger (target_type, target_id, schedule_type) values ('JOB', ?, 'MANUAL')", supprime);
        j.update("insert into job_trigger (target_type, target_id, schedule_type) values ('JOB', ?, 'MANUAL')", partageNull);

        String step = "insert into chain_step (chain_id, job_id, name, order_hint, retired) values (?, ?, ?, 1, ?)";
        j.update(step, c1, propre, "s-propre", false);
        j.update(step, c1, partagePost, "s-post-c1", false);
        j.update(step, c2, partagePost, "s-post-c2", false);
        j.update(step, c2, partageNull, "s-partage-c2", false);
        j.update(step, c3, partageNull, "s-partage-c3", false);
        j.update(step, c3, retire, "s-retire", true);
        j.update(step, c1, conflit, "s-conflit", false);

        j.update("insert into production (chain_id, date_production, status) values (?, DATE '2026-01-10', 'DONE_OK')", c2);
        long prod = id(j, "select id from production");
        long sPartageC3 = id(j, "select id from chain_step where name = 's-partage-c3'");
        j.update("insert into run (production_id, chain_step_id, job_id, status, attempt) values (?, ?, ?, 'DONE_OK', 0)",
                prod, sPartageC3, partageNull);
        j.update("insert into run (production_id, job_id, status, attempt) values (?, ?, 'DONE_OK', 0)", prod, orphelinRun);

        flyway(ds, null).migrate();

        // 1. sans propriétaire utilisé : l'original va à la plus petite chaîne, une copie complète pour l'autre
        assertThat(id(j, "select chain_id from job where id = ?", partageNull)).isEqualTo(c2);
        Map<String, Object> copie = j.queryForMap("select * from job where copie_de = ? and chain_id = ?", partageNull, c3);
        assertThat(copie).containsEntry("NAME", "partage-null").containsEntry("TASK_PAYLOAD", "echo partage")
                .containsEntry("TIMEOUT_SECONDS", 77).containsEntry("RETRY_COUNT", 2).containsEntry("PRIORITE", 9)
                .containsEntry("SORTIES", "X=a").containsEntry("DESCRIPTION", "d");
        long copieId = ((Number) copie.get("ID")).longValue();
        assertThat(j.queryForObject("select quantite from job_ressource where job_id = ? and ressource_id = ?",
                Integer.class, copieId, pool)).isEqualTo(2);
        assertThat(id(j, "select job_id from chain_step where name = 's-partage-c3'")).isEqualTo(copieId);
        assertThat(id(j, "select job_id from chain_step where name = 's-partage-c2'")).isEqualTo(partageNull);
        // le run garde le job d'origine
        assertThat(id(j, "select job_id from run where chain_step_id = ?", sPartageC3)).isEqualTo(partageNull);
        // étape retirée : rattache aussi
        assertThat(id(j, "select chain_id from job where id = ?", retire)).isEqualTo(c3);
        // 2. partage créé après V21 : le propriétaire garde l'original, c2 reçoit une copie
        assertThat(id(j, "select chain_id from job where id = ?", partagePost)).isEqualTo(c1);
        long copiePost = id(j, "select job_id from chain_step where name = 's-post-c2'");
        assertThat(copiePost).isNotEqualTo(partagePost);
        assertThat(id(j, "select chain_id from job where id = ?", copiePost)).isEqualTo(c2);
        assertThat(id(j, "select job_id from chain_step where name = 's-post-c1'")).isEqualTo(partagePost);
        // nom déjà pris dans la chaîne : suffixe « (chaîne) »
        assertThat(id(j, "select chain_id from job where id = ?", conflit)).isEqualTo(c1);
        assertThat(j.queryForObject("select name from job where id = ?", String.class, conflit)).isEqualTo("propre (c1)");
        assertThat(j.queryForObject("select name from job where id = ?", String.class, propre)).isEqualTo("propre");
        // 3. orphelins : avec run rattaché à la chaîne de la production, sans run supprimé avec ses dépendances
        assertThat(id(j, "select chain_id from job where id = ?", orphelinRun)).isEqualTo(c2);
        assertThat(id(j, "select job_id from run where job_id = ?", orphelinRun)).isEqualTo(orphelinRun);
        assertThat(j.queryForObject("select count(*) from job where id = ?", Integer.class, supprime)).isZero();
        assertThat(j.queryForObject("select count(*) from job_ressource where job_id = ?", Integer.class, supprime)).isZero();
        assertThat(j.queryForObject("select count(*) from job_trigger where target_type = 'JOB' and target_id = ?",
                Integer.class, supprime)).isZero();
        assertThat(j.queryForObject("select count(*) from job_trigger where target_type = 'JOB' and target_id = ?",
                Integer.class, partageNull)).isEqualTo(1);
        // 4. schéma : chain_id NOT NULL, plus d'application_id, unicité (chaîne, nom)
        assertThat(j.queryForList("select column_name from information_schema.columns where lower(table_name) = 'job'"
                + " and lower(column_name) = 'application_id'")).isEmpty();
        assertThat(j.queryForObject("select count(*) from job where chain_id is null", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from chain_step s join job jb on jb.id = s.job_id"
                + " where jb.chain_id <> s.chain_id", Integer.class)).isZero();
        assertThatThrownBy(() -> j.update("insert into job (name, type, chain_id) values ('x', 'SHELL', null)"))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> j.update("insert into job (name, type, chain_id) values ('propre', 'SHELL', ?)", c1))
                .isInstanceOf(DataAccessException.class);
        // 5. audit : compteurs et noms supprimés, jamais de payload
        List<String> audits = j.queryForList("select details from audit_log where action = 'MIGRATION_SANS_REGROUPEMENT'"
                + " and who = 'migration V43' and target = 'jobs'", String.class);
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0)).contains("« orphelin-supprime »").doesNotContain("echo").doesNotContain("orphelin-run");
        // 6. sous-chaînes par nom : réécrites en chainId (autres champs gardés), introuvable laissée et listée
        String reecrit = j.queryForObject("select task_payload from job where name = 'sub-nom'", String.class);
        assertThat(reecrit).contains("\"chainId\":" + c2).contains("\"offsetDays\":-1")
                .doesNotContain("\"chain\":").doesNotContain("application");
        assertThat(j.queryForObject("select task_payload from job where name = 'sub-inconnu'", String.class))
                .contains("nexistepas");
        assertThat(j.queryForList("select details from audit_log where target = 'sous-chaines'", String.class))
                .singleElement().satisfies(d -> assertThat(d).contains("cible introuvable"));
    }
}
