package db.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * V55 (#281) : ressources, connexions et calendriers peuvent être partagés.
 * <ol>
 *   <li>{@code environment_id} devient facultatif : renseigné = environnement propriétaire, nul = objet « global » ;</li>
 *   <li>le nom devient unique globalement (plus par environnement). Les homonymes (insensibles à la casse) sont TOUS
 *       renommés {@code <CODE ENV>_<nom>} (tronqué à 128 caractères, puis {@code _<id>} si un doublon reste) ; pour une
 *       connexion renommée, le champ {@code connexion} du {@code task_payload} des jobs de son environnement qui la
 *       désignaient est réécrit (seul ce champ change ; les instantanés {@code chain_version}, immuables, ne sont pas
 *       touchés). Un calendrier et une ressource sont référencés par id : seul leur nom change ;</li>
 *   <li>tables de partage {@code connexion_partage}, {@code calendar_partage}, {@code ressource_partage} : environnements
 *       autorisés en plus du propriétaire (cascade à la suppression de l'objet ou de l'environnement) ;</li>
 *   <li>audit {@code MIGRATION_OBJETS_PARTAGEABLES} (un par environnement touché, noms seulement) s'il y a eu des renommages.</li>
 * </ol>
 * Java : réécriture du JSON des payloads portable H2 / PostgreSQL. Aucune valeur de secret lue.
 */
public class V55__ObjetsPartageables extends BaseJavaMigration {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int LONGUEUR_NOM = 128;
    private static final Set<String> TYPES_A_CONNEXION =
            Set.of("SQL_SCRIPT", "SSH", "SFTP", "FILE_WATCH", "EMAIL", "MESSAGE");

    // Pas de classe imbriquée : le test PostgresMigrationsTest compte les classes V*.class du répertoire de migrations.

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        Map<Long, String> codeEnv = new HashMap<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT id, code FROM environment")) {
            while (rs.next()) {
                codeEnv.put(rs.getLong(1), rs.getString(2));
            }
        }
        Map<Long, List<String>> renommages = new LinkedHashMap<>();
        for (String table : new String[]{"connexion", "calendar", "ressource"}) {
            for (Object[] r : renommer(c, table, codeEnv)) {
                long env = (Long) r[0];
                renommages.computeIfAbsent(env, k -> new ArrayList<>())
                        .add(libelle(table) + " « " + r[1] + " » -> « " + r[2] + " »");
                if ("connexion".equals(table)) {
                    reecrirePayloads(c, env, (String) r[1], (String) r[2]);
                }
            }
        }
        try (Statement s = c.createStatement()) {
            for (String table : new String[]{"connexion", "calendar", "ressource"}) {
                s.execute("ALTER TABLE " + table + " ALTER COLUMN environment_id DROP NOT NULL");
            }
            s.execute("ALTER TABLE connexion DROP CONSTRAINT uq_connexion_env_name");
            s.execute("ALTER TABLE calendar DROP CONSTRAINT uq_calendar_env_name");
            s.execute("DROP INDEX uq_ressource_env_nom");
            s.execute("ALTER TABLE connexion ADD CONSTRAINT uq_connexion_name UNIQUE (name)");
            s.execute("ALTER TABLE calendar ADD CONSTRAINT uq_calendar_name UNIQUE (name)");
            s.execute("CREATE UNIQUE INDEX uq_ressource_name ON ressource (name)");
            for (String[] t : new String[][]{{"connexion", "connexion_id"}, {"calendar", "calendar_id"}, {"ressource", "ressource_id"}}) {
                String partage = t[0] + "_partage";
                s.execute("CREATE TABLE " + partage + " (" + t[1] + " BIGINT NOT NULL REFERENCES " + t[0]
                        + " (id) ON DELETE CASCADE, environment_id BIGINT NOT NULL REFERENCES environment (id) ON DELETE CASCADE, "
                        + "PRIMARY KEY (" + t[1] + ", environment_id))");
                s.execute("CREATE INDEX idx_" + partage + "_env ON " + partage + " (environment_id)");
            }
        }
        if (!renommages.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (ts, action, target, who, details, "
                    + "environment_code) VALUES (CURRENT_TIMESTAMP, 'MIGRATION_OBJETS_PARTAGEABLES', ?, 'migration V55', ?, ?)")) {
                for (Map.Entry<Long, List<String>> e : renommages.entrySet()) {
                    ps.setString(1, "environment " + e.getKey());
                    ps.setString(2, "Homonymes renommés (le nom devient unique globalement) : " + String.join(" ; ", e.getValue()));
                    ps.setString(3, codeEnv.get(e.getKey()));
                    ps.executeUpdate();
                }
            }
        }
    }

    private static String libelle(String table) {
        return switch (table) {
            case "connexion" -> "connexion";
            case "calendar" -> "calendrier";
            default -> "ressource";
        };
    }

    /** Renomme tous les homonymes de la table ; renvoie {environnement, ancien nom, nouveau nom}. */
    private static List<Object[]> renommer(Connection c, String table, Map<Long, String> codeEnv) throws Exception {
        List<Object[]> lignes = new ArrayList<>(); // {id, environnement, nom} : pas de classe imbriquée (voir plus haut)
        Map<String, Integer> occurrences = new HashMap<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT id, environment_id, name FROM " + table + " ORDER BY id")) {
            while (rs.next()) {
                lignes.add(new Object[]{rs.getLong(1), rs.getLong(2), rs.getString(3)});
                occurrences.merge(rs.getString(3).toLowerCase(Locale.ROOT), 1, Integer::sum);
            }
        }
        Set<String> pris = new java.util.HashSet<>();
        for (Object[] l : lignes) {
            String nom = (String) l[2];
            if (occurrences.get(nom.toLowerCase(Locale.ROOT)) == 1) {
                pris.add(nom.toLowerCase(Locale.ROOT));
            }
        }
        List<Object[]> resultat = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("UPDATE " + table + " SET name = ? WHERE id = ?")) {
            for (Object[] l : lignes) {
                long id = (Long) l[0];
                long env = (Long) l[1];
                String nom = (String) l[2];
                if (occurrences.get(nom.toLowerCase(Locale.ROOT)) == 1) {
                    continue;
                }
                String candidat = tronquer(codeEnv.get(env) + "_" + nom, 0);
                if (!pris.add(candidat.toLowerCase(Locale.ROOT))) {
                    candidat = tronquer(codeEnv.get(env) + "_" + nom, ("_" + id).length()) + "_" + id;
                    pris.add(candidat.toLowerCase(Locale.ROOT));
                }
                ps.setString(1, candidat);
                ps.setLong(2, id);
                ps.executeUpdate();
                resultat.add(new Object[]{env, nom, candidat});
            }
        }
        return resultat;
    }

    private static String tronquer(String nom, int reserve) {
        return nom.length() <= LONGUEUR_NOM - reserve ? nom : nom.substring(0, LONGUEUR_NOM - reserve);
    }

    /** Champ {@code connexion} du payload des jobs (des chaînes de l'environnement) qui désignaient l'ancien nom. */
    private static void reecrirePayloads(Connection c, long env, String ancien, String nouveau) throws Exception {
        Map<Long, String> aReecrire = new LinkedHashMap<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT j.id, j.type, j.task_payload FROM job j "
                + "JOIN chain ch ON ch.id = j.chain_id WHERE ch.environment_id = ? AND j.task_payload IS NOT NULL")) {
            ps.setLong(1, env);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!TYPES_A_CONNEXION.contains(rs.getString(2))) {
                        continue;
                    }
                    try {
                        JsonNode payload = MAPPER.readTree(rs.getString(3));
                        if (payload.isObject() && ancien.equals(payload.path("connexion").asText(null))) {
                            ((ObjectNode) payload).put("connexion", nouveau);
                            aReecrire.put(rs.getLong(1), MAPPER.writeValueAsString(payload));
                        }
                    } catch (Exception e) {
                        // payload non JSON : ne désigne aucune connexion
                    }
                }
            }
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE job SET task_payload = ? WHERE id = ?")) {
            for (Map.Entry<Long, String> e : aReecrire.entrySet()) {
                ps.setString(1, e.getValue());
                ps.setLong(2, e.getKey());
                ps.executeUpdate();
            }
        }
    }
}
