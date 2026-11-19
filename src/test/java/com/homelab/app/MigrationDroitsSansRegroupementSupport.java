package com.homelab.app;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Jeu de données de la migration V39 (droits sans ancien regroupement) : joue les migrations jusqu'à V38, charge deux
 * anciens regroupements, des chaînes dans {@code _OLD_} et dans un autre environnement, des profils porteurs de droits
 * d'application et de connexion, migre V39, puis vérifie. Partagé par les tests H2 et PostgreSQL embarqué.
 */
final class MigrationDroitsSansRegroupementSupport {

    private MigrationDroitsSansRegroupementSupport() {
    }

    private static Flyway flyway(DataSource ds, String cible) {
        var conf = Flyway.configure().dataSource(ds)
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).locations("classpath:db/migration");
        if (cible != null) {
            conf.target(cible);
        }
        return conf.load();
    }

    static long id(JdbcTemplate j, String sql, Object... args) {
        return j.queryForObject(sql, Long.class, args);
    }

    static void migrerEtVerifier(DataSource ds) {
        flyway(ds, "38").migrate();
        JdbcTemplate j = new JdbcTemplate(ds);
        charger(j);
        long versionAvant = id(j, "select version from securite_version where id = 1");
        flyway(ds, null).migrate();
        verifier(j, versionAvant);
    }

    private static void charger(JdbcTemplate j) {
        j.update("insert into environment (code, description) values ('PROD', 'production')");
        long ancien = id(j, "select id from environment where code = '_OLD_'");
        long prod = id(j, "select id from environment where code = 'PROD'");
        for (String code : new String[]{"FIN", "RH"}) {
            j.update("insert into application (code, name) values (?, ?)", code, "App " + code);
        }
        long fin = id(j, "select id from application where code = 'FIN'");
        long rh = id(j, "select id from application where code = 'RH'");

        String chaine = "insert into chain (application_id, environment_id, name) values (?, ?, ?)";
        j.update(chaine, fin, ancien, "c1");
        j.update(chaine, fin, prod, "c2");
        j.update(chaine, rh, ancien, "c3");
        j.update("insert into connexion (application_id, environment_id, name, type, host, secret_ref)"
                + " values (?, ?, 'base-fin', 'JDBC', 'h', 'FIN_PWD')", fin, prod);
        j.update("insert into connexion (application_id, environment_id, name, type, host, secret_ref)"
                + " values (?, ?, 'base-rh', 'JDBC', 'h', 'RH_PWD')", rh, ancien);
        j.update("insert into calendar (application_id, environment_id, name) values (?, ?, 'ouvres-rh')", rh, prod);

        String droit = "insert into droit (application_id, portee, type, action) values (?, ?, ?, ?)";
        for (String[] d : new String[][]{{"CHAINE", "WRITE"}, {"CHAINE", "READ"}, {"MEP", "EXECUTE"},
                {"CONNEXION", "READ"}, {"CONNEXION", "WRITE"}}) {
            j.update(droit, fin, "FIN", d[0], d[1]);
        }
        for (String[] d : new String[][]{{"CHAINE", "READ"}, {"CALENDRIER", "READ"}}) {
            j.update(droit, rh, "RH", d[0], d[1]);
        }
        j.update("insert into profil (code, libelle) values ('P1', 'p1')");
        j.update("insert into profil (code, libelle) values ('P2', 'p2')");
        long p1 = id(j, "select id from profil where code = 'P1'");
        long p2 = id(j, "select id from profil where code = 'P2'");
        long admin = id(j, "select id from profil where code = 'ADMIN'");
        lier(j, p1, "FIN", "CHAINE", "WRITE");
        lier(j, p1, "FIN", "MEP", "EXECUTE");
        lier(j, p1, "FIN", "CONNEXION", "READ");
        lier(j, p2, "RH", "CHAINE", "READ");
        lier(j, p2, "RH", "CALENDRIER", "READ");
        lier(j, admin, "FIN", "CHAINE", "READ");
    }

    private static void lier(JdbcTemplate j, long profil, String portee, String type, String action) {
        j.update("insert into profil_droit (profil_id, droit_id) select ?, id from droit where portee = ? and type = ? and action = ?",
                profil, portee, type, action);
    }

    /** Codes de droit (portée:type:action) portés par un profil. */
    private static List<String> droitsDe(JdbcTemplate j, String profil) {
        return j.queryForList("select d.portee || ':' || d.type || ':' || d.action from droit d"
                + " join profil_droit pd on pd.droit_id = d.id join profil p on p.id = pd.profil_id"
                + " where p.code = ? order by 1", String.class, profil);
    }

    private static void verifier(JdbcTemplate j, long versionAvant) {
        long c1 = id(j, "select id from chain where name = 'c1'");
        long c2 = id(j, "select id from chain where name = 'c2'");
        long c3 = id(j, "select id from chain where name = 'c3'");

        // plus aucun droit d'ancien regroupement
        // (V44 supprime ensuite la colonne droit.application_id)
        assertThat(j.queryForObject("select count(*) from information_schema.columns where lower(table_name) = 'droit'"
                + " and lower(column_name) = 'application_id'", Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from droit where portee in ('FIN', 'RH')", Integer.class)).isZero();

        // type d'application : sur chaque chaîne issue du regroupement, mêmes profils
        assertThat(droitsDe(j, "P1")).containsExactlyInAnyOrder(
                "APP:" + c1 + ":CHAINE:WRITE", "APP:" + c2 + ":CHAINE:WRITE",
                "APP:" + c1 + ":MEP:EXECUTE", "APP:" + c2 + ":MEP:EXECUTE",
                "ENV:_OLD_:CONNEXION:READ", "ENV:PROD:CONNEXION:READ");
        assertThat(droitsDe(j, "P2")).containsExactlyInAnyOrder(
                "APP:" + c3 + ":CHAINE:READ", "ENV:_OLD_:CALENDRIER:READ", "ENV:PROD:CALENDRIER:READ");
        assertThat(droitsDe(j, "ADMIN")).containsExactlyInAnyOrder(
                "APP:" + c1 + ":CHAINE:READ", "APP:" + c2 + ":CHAINE:READ");

        // lignes de droit créées pour les droits non portés (catalogue complet), avec la clé de portée
        Map<String, Object> ligne = j.queryForMap("select chain_id, environment_id from droit"
                + " where portee = ? and type = 'CHAINE' and action = 'READ'", "APP:" + c2);
        assertThat(ligne.get("CHAIN_ID")).isEqualTo(c2);
        assertThat(ligne.get("ENVIRONMENT_ID")).isNull();
        Map<String, Object> env = j.queryForMap("select chain_id, environment_id from droit where portee = 'ENV:PROD'"
                + " and type = 'CONNEXION' and action = 'WRITE'");
        assertThat(env.get("ENVIRONMENT_ID")).isEqualTo(id(j, "select id from environment where code = 'PROD'"));
        assertThat(env.get("CHAIN_ID")).isNull();
        assertThat(j.queryForObject("select count(*) from profil_droit pd join droit d on d.id = pd.droit_id"
                + " where d.portee = 'ENV:PROD' and d.type = 'CONNEXION' and d.action = 'WRITE'", Integer.class)).isZero();
        // pas de droit d'application pour les types d'environnement, ni d'environnement pour les types d'application
        assertThat(j.queryForObject("select count(*) from droit where portee like 'APP:%' and type in ('CONNEXION', 'CALENDRIER', 'RESSOURCE')",
                Integer.class)).isZero();
        assertThat(j.queryForObject("select count(*) from droit where portee like 'ENV:%' and type not in ('CONNEXION', 'CALENDRIER', 'RESSOURCE')",
                Integer.class)).isZero();
        // RH n'a aucun droit sur la chaîne d'un autre regroupement
        assertThat(j.queryForObject("select count(*) from droit where portee in (?, ?)", Integer.class, "APP:" + c1, "APP:" + c2))
                .isEqualTo(3 + 3); // CHAINE WRITE+READ, MEP:EXECUTE pour chacune des deux chaînes de FIN, rien de RH

        // invalidation des caches de droits
        assertThat(id(j, "select version from securite_version where id = 1")).isEqualTo(versionAvant + 1);

        // audit : profils élargis (hors profils système), sans donnée sensible
        List<String> audits = j.queryForList("select details from audit_log where action = 'MIGRATION_SANS_REGROUPEMENT'", String.class);
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0)).contains("P1").contains("P2").doesNotContain("ADMIN");
        assertThat(j.queryForObject("select target || '|' || who from audit_log where action = 'MIGRATION_SANS_REGROUPEMENT'", String.class))
                .isEqualTo("securite|migration V39");
    }
}
