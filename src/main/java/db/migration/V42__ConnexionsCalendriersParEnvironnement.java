package db.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * V42 : connexions et calendriers deviennent des objets d'environnement.
 * <ol>
 *   <li>{@code environment_id} nul rempli : environnement de même code que l'ancien regroupement s'il existe, sinon
 *       {@code _OLD_} (créé au besoin) ;</li>
 *   <li>connexion désignée par un job (payload {@code connexion}) dont la chaîne est dans un autre environnement que
 *       celle-ci : copiée dans l'environnement de la chaîne (voir {@code copierConnexionsDesChainesDeplacees}), puis traitée comme un doublon
 *       éventuel ;</li>
 *   <li>doublons de nom dans un même environnement : la plus petite id garde le nom, les autres deviennent
 *       {@code <nom> (<code de l'ancien regroupement>)} (tronqué pour tenir dans 128 caractères), puis {@code #<id>}
 *       si un doublon reste. Pour une connexion renommée, le champ {@code connexion} du {@code task_payload} des jobs
 *       qui la désignaient est réécrit (jobs d'une chaîne de l'ancien regroupement située dans le même environnement ;
 *       à défaut de chaîne propriétaire, jobs de l'ancien regroupement) ; seul ce champ change. Les instantanés
 *       {@code chain_version} (immuables) ne sont pas touchés. Un calendrier est référencé par id : seul son nom change ;</li>
 *   <li>{@code connexion.prefixe_secret_herite} = code de l'ancien regroupement (préfixe de secret toujours accepté) ;</li>
 *   <li>{@code environment_id NOT NULL}, unicité {@code (environment_id, name)}, suppression de {@code application_id}
 *       (et de l'ancienne unicité par application) ;</li>
 *   <li>audit {@code MIGRATION_SANS_REGROUPEMENT} (un par environnement touché, noms seulement) s'il y a eu des renommages.</li>
 * </ol>
 * Java (et non SQL) : analyse et réécriture du JSON des payloads portables H2 / PostgreSQL. Aucune valeur de secret lue.
 */
public class V42__ConnexionsCalendriersParEnvironnement extends BaseJavaMigration {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int LONGUEUR_NOM = 128;
    private static final Set<String> TYPES_A_CONNEXION =
            Set.of("SQL_SCRIPT", "SSH", "SFTP", "FILE_WATCH", "EMAIL", "MESSAGE");

    // Pas de classe imbriquée : le test PostgresMigrationsTest compte les classes V*.class du répertoire de migrations.

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        try (Statement s = c.createStatement()) {
            s.execute("INSERT INTO environment (code, description) SELECT '_OLD_', "
                    + "'Applications migrées depuis l''ancien regroupement' WHERE NOT EXISTS "
                    + "(SELECT 1 FROM environment WHERE code = '_OLD_')");
            for (String table : new String[]{"connexion", "calendar"}) {
                s.execute("UPDATE " + table + " SET environment_id = COALESCE("
                        + "(SELECT e.id FROM environment e JOIN application a ON a.code = e.code WHERE a.id = "
                        + table + ".application_id), (SELECT e.id FROM environment e WHERE e.code = '_OLD_')) "
                        + "WHERE environment_id IS NULL");
            }
            s.execute("ALTER TABLE connexion ADD COLUMN prefixe_secret_herite VARCHAR(64)");
            s.execute("UPDATE connexion SET prefixe_secret_herite = (SELECT SUBSTRING(a.code, 1, 64) FROM application a "
                    + "WHERE a.id = connexion.application_id)");
            // une copie garde application_id et nom : l'ancienne unicité par regroupement ne tient plus
            s.execute("ALTER TABLE connexion DROP CONSTRAINT uq_connexion_app_name");
        }
        Map<Long, String> codeEnv = new HashMap<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT id, code FROM environment")) {
            while (rs.next()) {
                codeEnv.put(rs.getLong(1), rs.getString(2));
            }
        }
        // environnement -> descriptions des renommages et copies (noms seulement)
        Map<Long, List<String>> renommages = new LinkedHashMap<>();
        // copies AVANT le dédoublonnage : une copie qui rencontre un nom déjà pris est renommée comme les autres doublons
        // (la plus récente, donc la copie) et les payloads de ses jobs réécrits par reecrirePayloads
        copierConnexionsDesChainesDeplacees(c, codeEnv, renommages);
        for (String table : new String[]{"connexion", "calendar"}) {
            for (Object[] r : renommer(c, table)) {
                renommages.computeIfAbsent((Long) r[ENV], k -> new ArrayList<>()).add(
                        ("connexion".equals(table) ? "connexion « " : "calendrier « ") + r[ANCIEN] + " » -> « " + r[NOUVEAU] + " »");
                if ("connexion".equals(table)) {
                    reecrirePayloads(c, r);
                }
            }
        }
        try (Statement s = c.createStatement()) {
            s.execute("ALTER TABLE connexion DROP COLUMN application_id");
            s.execute("ALTER TABLE calendar DROP COLUMN application_id");
            s.execute("ALTER TABLE connexion ALTER COLUMN environment_id SET NOT NULL");
            s.execute("ALTER TABLE calendar ALTER COLUMN environment_id SET NOT NULL");
            s.execute("ALTER TABLE connexion ADD CONSTRAINT uq_connexion_env_name UNIQUE (environment_id, name)");
            s.execute("ALTER TABLE calendar ADD CONSTRAINT uq_calendar_env_name UNIQUE (environment_id, name)");
        }
        if (!renommages.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (ts, action, target, who, details, "
                    + "environment_code) VALUES (CURRENT_TIMESTAMP, 'MIGRATION_SANS_REGROUPEMENT', ?, 'migration V42', ?, ?)")) {
                for (Map.Entry<Long, List<String>> e : renommages.entrySet()) {
                    ps.setString(1, "environment " + e.getKey());
                    ps.setString(2, "Connexions et calendriers de l'environnement (copies, doublons renommés) : " + String.join(" ; ", e.getValue()));
                    ps.setString(3, codeEnv.get(e.getKey()));
                    ps.executeUpdate();
                }
            }
        }
    }

    /**
     * Un job résolvait sa connexion par son ancien regroupement ; elle se résoudra par l'environnement de sa chaîne.
     * Pour chaque job (chaîne propriétaire, ou chaînes de ses étapes) dont le payload désigne une connexion de son ancien
     * regroupement située dans un AUTRE environnement que celui de la chaîne, la connexion est copiée dans cet
     * environnement (mêmes colonnes, même {@code secret_ref}, même préfixe hérité : aucune valeur de secret en base),
     * sauf si une copie du même regroupement et du même nom y est déjà.
     */
    private static void copierConnexionsDesChainesDeplacees(Connection c, Map<Long, String> codeEnv, Map<Long, List<String>> audit) throws Exception {
        List<String> colonnes = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM connexion WHERE 1 = 0")) {
            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String col = md.getColumnName(i);
                if (!col.equalsIgnoreCase("id") && !col.equalsIgnoreCase("environment_id")) {
                    colonnes.add(col);
                }
            }
        }
        String liste = String.join(", ", colonnes);
        // (job, regroupement du job, type, payload, environnement de la chaîne)
        List<Object[]> paires = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT j.id, j.application_id, j.type, j.task_payload, ch.environment_id FROM job j "
                        + "JOIN chain ch ON ch.id = j.chain_id WHERE j.task_payload IS NOT NULL "
                        + "UNION SELECT j.id, j.application_id, j.type, j.task_payload, ch.environment_id FROM job j "
                        + "JOIN chain_step st ON st.job_id = j.id JOIN chain ch ON ch.id = st.chain_id "
                        + "WHERE j.task_payload IS NOT NULL")) {
            while (rs.next()) {
                if (TYPES_A_CONNEXION.contains(rs.getString(3))) {
                    paires.add(new Object[]{rs.getLong(1), rs.getLong(2), rs.getString(4), rs.getLong(5)});
                }
            }
        }
        for (Object[] p : paires) {
            String nom;
            try {
                JsonNode noeud = MAPPER.readTree((String) p[2]);
                if (!(noeud instanceof ObjectNode) || !noeud.path("connexion").isTextual()) {
                    continue;
                }
                nom = noeud.get("connexion").asText();
            } catch (Exception e) {
                continue; // non JSON : ne désigne aucune connexion
            }
            long regroupement = (Long) p[1];
            long env = (Long) p[3];
            Long source = null;
            long envSource = 0;
            boolean presente = false;
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, environment_id FROM connexion WHERE application_id = ? AND name = ? ORDER BY id")) {
                ps.setLong(1, regroupement);
                ps.setString(2, nom);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (rs.getLong(2) == env) {
                            presente = true;
                        } else if (source == null) {
                            source = rs.getLong(1);
                            envSource = rs.getLong(2);
                        }
                    }
                }
            }
            if (presente || source == null) {
                continue;
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO connexion (" + liste + ", environment_id) SELECT "
                    + liste + ", ? FROM connexion WHERE id = ?")) {
                ps.setLong(1, env);
                ps.setLong(2, source);
                ps.executeUpdate();
            }
            audit.computeIfAbsent(env, k -> new ArrayList<>()).add("connexion « " + nom + " » copiée depuis l'environnement "
                    + codeEnv.get(envSource) + " (jobs de cette application)");
        }
    }

    // Renommage = Object[]{id, environnement, ancien nom, nouveau nom, ancien regroupement} (pas de classe imbriquée)
    private static final int ID = 0, ENV = 1, ANCIEN = 2, NOUVEAU = 3, REGROUPEMENT = 4;

    /** Renomme les doublons de la table ; renvoie ce qui a été renommé. */
    private static List<Object[]> renommer(Connection c, String table) throws SQLException {
        List<Object[]> lignes = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT t.id, t.environment_id, t.name, t.application_id, a.code FROM "
                     + table + " t JOIN application a ON a.id = t.application_id ORDER BY t.id")) {
            while (rs.next()) {
                // le code de l'ancien regroupement tient lieu de nouveau nom, provisoirement
                lignes.add(new Object[]{rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(5), rs.getLong(4)});
            }
        }
        Set<String> pris = new HashSet<>();
        List<Object[]> doublons = new ArrayList<>();
        for (Object[] r : lignes) {
            if (!pris.add(r[ENV] + "\u0000" + r[ANCIEN])) {
                doublons.add(r);
            }
        }
        for (Object[] r : doublons) {
            String ancien = (String) r[ANCIEN];
            String suffixe = " (" + r[NOUVEAU] + ")";
            String candidat = tronquer(ancien, LONGUEUR_NOM - suffixe.length()) + suffixe;
            if (!pris.add(r[ENV] + "\u0000" + candidat)) {
                suffixe = " #" + r[ID];
                candidat = tronquer(ancien, LONGUEUR_NOM - suffixe.length()) + suffixe;
                pris.add(r[ENV] + "\u0000" + candidat);
            }
            r[NOUVEAU] = candidat;
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE " + table + " SET name = ? WHERE id = ?")) {
            for (Object[] r : doublons) {
                ps.setString(1, (String) r[NOUVEAU]);
                ps.setLong(2, (Long) r[ID]);
                ps.executeUpdate();
            }
        }
        return doublons;
    }

    private static String tronquer(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** Réécrit le champ {@code connexion} (seul) des payloads des jobs qui désignaient la connexion renommée. */
    private static void reecrirePayloads(Connection c, Object[] r) throws SQLException {
        List<long[]> ids = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT j.id, j.type, j.task_payload FROM job j WHERE "
                + "(j.chain_id IN (SELECT ch.id FROM chain ch WHERE ch.application_id = ? AND ch.environment_id = ?) "
                + " OR (j.chain_id IS NULL AND j.application_id = ?)) AND j.task_payload IS NOT NULL")) {
            ps.setLong(1, (Long) r[REGROUPEMENT]);
            ps.setLong(2, (Long) r[ENV]);
            ps.setLong(3, (Long) r[REGROUPEMENT]);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (TYPES_A_CONNEXION.contains(rs.getString(2))) {
                        ids.add(new long[]{rs.getLong(1)});
                        payloads.add(rs.getString(3));
                    }
                }
            }
        }
        try (PreparedStatement maj = c.prepareStatement("UPDATE job SET task_payload = ? WHERE id = ?")) {
            for (int i = 0; i < ids.size(); i++) {
                try {
                    JsonNode noeud = MAPPER.readTree(payloads.get(i));
                    if (noeud instanceof ObjectNode objet && objet.path("connexion").isTextual()
                            && r[ANCIEN].equals(objet.get("connexion").asText())) {
                        objet.put("connexion", (String) r[NOUVEAU]);
                        maj.setString(1, MAPPER.writeValueAsString(objet));
                        maj.setLong(2, ids.get(i)[0]);
                        maj.executeUpdate();
                    }
                } catch (Exception e) {
                    // payload non JSON : ne désigne aucune connexion, laissé tel quel
                }
            }
        }
    }
}
