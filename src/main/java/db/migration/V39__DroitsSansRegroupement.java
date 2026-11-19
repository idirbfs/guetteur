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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * V39 : les droits portés par l'ancien regroupement (table {@code application}, portée = code du regroupement)
 * disparaissent ; il ne reste que les portées {@code GLOBAL}, {@code ENV:<code>} et {@code APP:<id de chaîne>}.
 * <ul>
 *   <li>type d'application (CHAINE, JOB, VARIABLE, DECLENCHEUR, ALERTE, PLANNING, PRODUCTION, AUDIT, MEP) : même droit
 *       {@code APP:<id>} sur chaque chaîne issue du regroupement, porté par les profils qui avaient l'ancien droit ;</li>
 *   <li>type d'environnement (CONNEXION, CALENDRIER, RESSOURCE) : même droit {@code ENV:<code>} sur chaque environnement qui
 *       contient une chaîne, une connexion ou un calendrier issus du regroupement (élargissement assumé, tracé dans
 *       l'audit {@code MIGRATION_SANS_REGROUPEMENT} : profils concernés, jamais de donnée sensible) ;</li>
 *   <li>les anciens droits sont ensuite supprimés (les liens de profil partent par cascade) et la version de sécurité
 *       incrémentée pour invalider les caches.</li>
 * </ul>
 * Java (et non SQL) pour rester portable H2 / PostgreSQL. Le SQL ne manipule que des identifiants.
 */
public class V39__DroitsSansRegroupement extends BaseJavaMigration {

    private static final Set<String> TYPES_ENVIRONNEMENT = Set.of("CONNEXION", "CALENDRIER", "RESSOURCE");
    private static final Pattern CODE_ENVIRONNEMENT = Pattern.compile("[A-Z0-9_-]{1,32}");

    // Pas de classe imbriquée : le test PostgresMigrationsTest compte les classes V*.class du répertoire de migrations.

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        List<String[]> anciens = lireAnciens(c);
        if (anciens.isEmpty()) {
            return;
        }
        Map<Long, Set<Long>> chainesParRegroupement = new HashMap<>();
        Map<Long, Set<Long>> environnementsParRegroupement = new HashMap<>();
        Map<Long, String> codesEnvironnement = new HashMap<>();
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("select id, code from environment")) {
                while (rs.next()) {
                    codesEnvironnement.put(rs.getLong(1), rs.getString(2));
                }
            }
            try (ResultSet rs = s.executeQuery("select id, application_id, environment_id from chain")) {
                while (rs.next()) {
                    long chaine = rs.getLong(1);
                    long regroupement = rs.getLong(2);
                    if (!rs.wasNull()) {
                        chainesParRegroupement.computeIfAbsent(regroupement, k -> new LinkedHashSet<>()).add(chaine);
                        long env = rs.getLong(3);
                        if (!rs.wasNull()) {
                            environnementsParRegroupement.computeIfAbsent(regroupement, k -> new LinkedHashSet<>()).add(env);
                        }
                    }
                }
            }
            for (String table : new String[]{"connexion", "calendar"}) {
                try (ResultSet rs = s.executeQuery("select application_id, environment_id from " + table)) {
                    while (rs.next()) {
                        long regroupement = rs.getLong(1);
                        boolean aRegroupement = !rs.wasNull();
                        long env = rs.getLong(2);
                        if (aRegroupement && !rs.wasNull()) {
                            environnementsParRegroupement.computeIfAbsent(regroupement, k -> new LinkedHashSet<>()).add(env);
                        }
                    }
                }
            }
        }

        // profils porteurs de chaque ancien droit, droits cibles déjà présents, liens déjà présents
        Map<Long, Set<Long>> profilsParAncien = new HashMap<>();
        Set<String> liens = new HashSet<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select profil_id, droit_id from profil_droit")) {
            while (rs.next()) {
                long profil = rs.getLong(1);
                long droit = rs.getLong(2);
                liens.add(profil + ":" + droit);
                profilsParAncien.computeIfAbsent(droit, k -> new LinkedHashSet<>()).add(profil);
            }
        }
        Map<String, Long> existants = new HashMap<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select id, portee, type, action from droit where application_id is null")) {
            while (rs.next()) {
                existants.put(cle(rs.getString(2), rs.getString(3), rs.getString(4)), rs.getLong(1));
            }
        }
        Map<Long, String> profilsSysteme = new HashMap<>();
        Map<Long, String> codesProfil = new HashMap<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select id, code, inclusion_auto from profil")) {
            while (rs.next()) {
                codesProfil.put(rs.getLong(1), rs.getString(2));
                if (!"AUCUNE".equals(rs.getString(3))) {
                    profilsSysteme.put(rs.getLong(1), rs.getString(2));
                }
            }
        }

        Set<String> profilsElargis = new TreeSet<>();
        try (PreparedStatement insChaine = c.prepareStatement(
                "insert into droit (application_id, chain_id, portee, type, action) values (null, ?, ?, ?, ?)", new String[]{"id"});
             PreparedStatement insEnv = c.prepareStatement(
                     "insert into droit (application_id, environment_id, portee, type, action) values (null, ?, ?, ?, ?)", new String[]{"id"});
             PreparedStatement insLien = c.prepareStatement("insert into profil_droit (profil_id, droit_id) values (?, ?)")) {
            for (String[] ancien : anciens) { // {id, regroupement, type, action}
                String type = ancien[2];
                String action = ancien[3];
                long regroupement = Long.parseLong(ancien[1]);
                Set<Long> profils = profilsParAncien.getOrDefault(Long.parseLong(ancien[0]), Set.of());
                if (TYPES_ENVIRONNEMENT.contains(type)) {
                    for (long env : environnementsParRegroupement.getOrDefault(regroupement, Set.of())) {
                        String code = codesEnvironnement.get(env);
                        if (code == null || !CODE_ENVIRONNEMENT.matcher(code).matches()) {
                            continue;
                        }
                        String portee = "ENV:" + code;
                        long droit = existants.computeIfAbsent(cle(portee, type, action),
                                k -> inserer(insEnv, env, portee, type, action));
                        for (long profil : profils) {
                            if (lier(insLien, liens, profil, droit) && !profilsSysteme.containsKey(profil)) {
                                profilsElargis.add(codesProfil.get(profil));
                            }
                        }
                    }
                } else {
                    for (long chaine : chainesParRegroupement.getOrDefault(regroupement, Set.of())) {
                        String portee = "APP:" + chaine;
                        long droit = existants.computeIfAbsent(cle(portee, type, action),
                                k -> inserer(insChaine, chaine, portee, type, action));
                        for (long profil : profils) {
                            lier(insLien, liens, profil, droit);
                        }
                    }
                }
            }
        }

        try (Statement s = c.createStatement()) {
            s.executeUpdate("delete from profil_droit where droit_id in (select id from droit where application_id is not null)");
            s.executeUpdate("delete from droit where application_id is not null");
            s.executeUpdate("update securite_version set version = version + 1 where id = 1");
        }

        if (!profilsElargis.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement(
                    "insert into audit_log (ts, action, target, who, details) values (CURRENT_TIMESTAMP, ?, ?, ?, ?)")) {
                ps.setString(1, "MIGRATION_SANS_REGROUPEMENT");
                ps.setString(2, "securite");
                ps.setString(3, "migration V39");
                ps.setString(4, "Droits de connexion, calendrier ou ressource d'un ancien regroupement convertis en droits "
                        + "d'environnement (élargis à tout l'environnement), profils concernés : " + String.join(", ", profilsElargis));
                ps.executeUpdate();
            }
        }
    }

    private static List<String[]> lireAnciens(Connection c) throws SQLException {
        List<String[]> anciens = new ArrayList<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("select id, application_id, type, action from droit where application_id is not null order by id")) {
            while (rs.next()) {
                anciens.add(new String[]{String.valueOf(rs.getLong(1)), String.valueOf(rs.getLong(2)), rs.getString(3), rs.getString(4)});
            }
        }
        return anciens;
    }

    /** Insère un droit cible ({@code propriétaire} = chaîne ou environnement) et rend son identifiant. */
    private static long inserer(PreparedStatement ps, long proprietaire, String portee, String type, String action) {
        try {
            ps.setLong(1, proprietaire);
            ps.setString(2, portee);
            ps.setString(3, type);
            ps.setString(4, action);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("V39 : insertion du droit " + portee + ":" + type + ":" + action + " impossible", e);
        }
    }

    private static String cle(String portee, String type, String action) {
        return portee + "|" + type + "|" + action;
    }

    /** Lie le profil au droit s'il ne l'est pas déjà ; vrai si le lien est nouveau. */
    private static boolean lier(PreparedStatement ps, Set<String> liens, long profil, long droit) throws SQLException {
        if (!liens.add(profil + ":" + droit)) {
            return false;
        }
        ps.setLong(1, profil);
        ps.setLong(2, droit);
        ps.executeUpdate();
        return true;
    }
}
