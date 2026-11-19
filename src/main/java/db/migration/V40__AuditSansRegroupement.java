package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * V40 : l'audit et le canal temps réel ne dépendent plus de l'ancien regroupement.
 * <ul>
 *   <li>{@code audit_log} gagne {@code environment_code} et {@code chain_id} (sans clé étrangère : l'audit survit à la
 *       chaîne), remplis pour les lignes existantes d'après la cible : {@code chain <id>} (la chaîne), {@code job <id>}
 *       (chaîne propriétaire), {@code production}/{@code run} (chaîne de la production), {@code trigger}/{@code variable}
 *       (chaîne visée), {@code connexion}/{@code calendar}/{@code ressource}/{@code environment} (environnement).
 *       Une ligne restée sans environnement mais portant l'ancien {@code application_code} prend l'environnement de
 *       même code s'il existe, sinon {@code _OLD_} ; sans rien de tout cela elle reste globale (nulle) ;</li>
 *   <li>{@code audit_log.application_code} puis {@code realtime_event.application_code} sont supprimées.</li>
 * </ul>
 * Java (et non SQL) : l'analyse des cibles « type id » doit rester portable H2 / PostgreSQL. Aucune valeur sensible lue.
 */
public class V40__AuditSansRegroupement extends BaseJavaMigration {

    private static final int LOT = 1000;

    // Pas de classe imbriquée : le test PostgresMigrationsTest compte les classes V*.class du répertoire de migrations.

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        try (Statement s = c.createStatement()) {
            s.execute("ALTER TABLE audit_log ADD COLUMN environment_code VARCHAR(64)");
            s.execute("ALTER TABLE audit_log ADD COLUMN chain_id BIGINT");
        }
        Map<Long, String> codeEnv = new HashMap<>();
        Map<String, Long> envParCode = new HashMap<>();
        Map<Long, long[]> chaines = new HashMap<>();       // chaîne -> {environnement}
        Map<Long, Long> jobsChaine = new HashMap<>();
        Map<Long, long[]> declencheurs = new HashMap<>();  // déclencheur -> {1 = chaîne | 2 = job, cible}
        Map<Long, Long> variablesChaine = new HashMap<>();
        Map<Long, Long> productionsChaine = new HashMap<>();
        Map<Long, Long> runsProduction = new HashMap<>();
        Map<String, Map<Long, Long>> envParObjet = new HashMap<>();
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT id, code FROM environment")) {
                while (rs.next()) {
                    codeEnv.put(rs.getLong(1), rs.getString(2));
                    envParCode.put(rs.getString(2), rs.getLong(1));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, environment_id FROM chain")) {
                while (rs.next()) {
                    chaines.put(rs.getLong(1), new long[]{rs.getLong(2)});
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, chain_id FROM job WHERE chain_id IS NOT NULL")) {
                while (rs.next()) {
                    jobsChaine.put(rs.getLong(1), rs.getLong(2));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, target_type, target_id FROM job_trigger")) {
                while (rs.next()) {
                    declencheurs.put(rs.getLong(1), new long[]{"JOB".equals(rs.getString(2)) ? 2 : 1, rs.getLong(3)});
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, scope_id FROM variable WHERE scope = 'CHAIN'")) {
                while (rs.next()) {
                    variablesChaine.put(rs.getLong(1), rs.getLong(2));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, chain_id FROM production")) {
                while (rs.next()) {
                    productionsChaine.put(rs.getLong(1), rs.getLong(2));
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, production_id FROM run")) {
                while (rs.next()) {
                    runsProduction.put(rs.getLong(1), rs.getLong(2));
                }
            }
            for (String table : new String[]{"connexion", "calendar", "ressource"}) {
                Map<Long, Long> m = new HashMap<>();
                try (ResultSet rs = s.executeQuery("SELECT id, environment_id FROM " + table
                        + " WHERE environment_id IS NOT NULL")) {
                    while (rs.next()) {
                        m.put(rs.getLong(1), rs.getLong(2));
                    }
                }
                envParObjet.put(table, m);
            }
        }

        int enAttente = 0;
        try (PreparedStatement maj = c.prepareStatement(
                "UPDATE audit_log SET environment_code = ?, chain_id = ? WHERE id = ?");
             Statement lecture = c.createStatement()) {
            // lecture complète avant les écritures : une seule connexion, on évite de lire pendant qu'on écrit
            List<Object[]> lignes = new ArrayList<>();
            try (ResultSet rs = lecture.executeQuery("SELECT id, target, application_code FROM audit_log")) {
                while (rs.next()) {
                    lignes.add(new Object[]{rs.getLong(1), rs.getString(2), rs.getString(3)});
                }
            }
            for (Object[] l : lignes) {
                long id = (Long) l[0];
                Long chaine = null;
                Long environnement = null;
                String[] p = l[1] == null ? new String[0] : ((String) l[1]).trim().split(" ");
                if (p.length == 2) {
                    Long numero = numero(p[1]);
                    switch (p[0]) {
                        case "chain" -> chaine = numero;
                        case "job" -> chaine = numero == null ? null : jobsChaine.get(numero);
                        case "production" -> chaine = numero == null ? null : productionsChaine.get(numero);
                        case "run" -> {
                            Long production = numero == null ? null : runsProduction.get(numero);
                            chaine = production == null ? null : productionsChaine.get(production);
                        }
                        case "trigger" -> {
                            long[] d = numero == null ? null : declencheurs.get(numero);
                            if (d != null) {
                                chaine = d[0] == 1 ? Long.valueOf(d[1]) : jobsChaine.get(d[1]);
                            }
                        }
                        case "variable" -> chaine = numero == null ? null : variablesChaine.get(numero);
                        case "connexion", "calendar", "ressource" ->
                                environnement = numero == null ? null : envParObjet.get(p[0]).get(numero);
                        case "environment" -> environnement = numero != null ? numero : envParCode.get(p[1]);
                        default -> { }
                    }
                }
                if (chaine != null) {
                    long[] ch = chaines.get(chaine);
                    if (ch != null) {
                        environnement = ch[0];
                    } else {
                        // chaîne supprimée depuis : on garde l'identifiant (historique), pas d'environnement connu
                        environnement = null;
                    }
                }
                String code = environnement == null ? null : codeEnv.get(environnement);
                if (code == null && l[2] != null) {
                    String ancien = (String) l[2];
                    code = envParCode.containsKey(ancien) ? ancien : (envParCode.containsKey("_OLD_") ? "_OLD_" : null);
                }
                if (code == null && chaine == null) {
                    continue;
                }
                maj.setString(1, code);
                maj.setObject(2, chaine);
                maj.setLong(3, id);
                maj.addBatch();
                if (++enAttente % LOT == 0) {
                    maj.executeBatch();
                }
            }
            maj.executeBatch();
        }
        try (Statement s = c.createStatement()) {
            s.execute("ALTER TABLE audit_log DROP COLUMN application_code");
            s.execute("ALTER TABLE realtime_event DROP COLUMN application_code");
            s.execute("CREATE INDEX idx_audit_environment_chain ON audit_log (environment_code, chain_id)");
        }
    }

    private static Long numero(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
