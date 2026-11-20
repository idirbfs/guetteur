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
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * V43 : un job appartient à UNE application (chaîne) et n'est pas partagé ({@code job.chain_id NOT NULL}).
 * <ol>
 *   <li>Job sans propriétaire utilisé par au moins une étape (étapes retirées incluses) : l'original va à la chaîne de
 *       plus petit id qui l'utilise ; une copie complète (toutes les colonnes de {@code job} et ses lignes
 *       {@code job_ressource}) est créée pour chaque autre chaîne, dont les étapes sont réaffectées ;</li>
 *   <li>job qui a un propriétaire mais que des étapes d'autres chaînes utilisent (partage créé après V21) : même
 *       traitement, une copie par autre chaîne ;</li>
 *   <li>job sans propriétaire ni étape : s'il a des runs, rattaché à la chaîne de la production de son run le plus
 *       récent ; sinon SUPPRIMÉ avec ses dépendances non historiques (déclencheurs {@code JOB} qui le visent,
 *       {@code job_ressource}) ; le champ {@code copie_de} de ses éventuelles copies est mis à nul ;</li>
 *   <li>nom unique par chaîne (insensible à la casse) : suffixe « (nom de la chaîne) » puis « #id » comme V21 ;</li>
 *   <li>{@code chain_id NOT NULL}, suppression de {@code application_id} ;</li>
 *   <li>audit {@code MIGRATION_SANS_REGROUPEMENT} global (compteurs et noms des jobs supprimés, jamais de payload).</li>
 * </ol>
 * Avant tout, les payloads {@code SUB_CHAIN} désignant la cible par nom et ancien regroupement
 * ({@code {"chain":"x","application":"CODE"}}) sont réécrits en {@code {"chainId":<id>, …}} (les autres champs sont
 * gardés) : la colonne {@code chain.application_id} disparaît en V44. Cible introuvable ou ambiguë : payload laissé tel
 * quel et listé dans l'audit {@code MIGRATION_SANS_REGROUPEMENT} (cible {@code sous-chaines}).
 * Les {@code run.job_id} ne sont jamais modifiés. Java (et non SQL) : copie de toutes les colonnes et noms uniques
 * portables H2 / PostgreSQL. Pas de classe imbriquée : le test PostgresMigrationsTest compte les classes V*.class.
 */
public class V43__JobsPropresObligatoires extends BaseJavaMigration {

    private static final int MAX_NOMS_AUDIT = 100;

    @Override
    public void migrate(Context context) throws Exception {
        Connection c = context.getConnection();
        reecrireSousChainesParNom(c);

        // état : jobs (id -> {nom, chaîne}), noms pris par chaîne, noms de chaînes
        Map<Long, String> nomJob = new LinkedHashMap<>();
        Map<Long, Long> chaineJob = new HashMap<>();
        Map<Long, Set<String>> pris = new HashMap<>();
        Map<Long, String> nomChaine = new HashMap<>();
        try (Statement s = c.createStatement()) {
            try (ResultSet rs = s.executeQuery("SELECT id, name, chain_id FROM job ORDER BY id")) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    long ch = rs.getLong(3);
                    boolean nul = rs.wasNull();
                    nomJob.put(id, rs.getString(2));
                    if (!nul) {
                        chaineJob.put(id, ch);
                        pris.computeIfAbsent(ch, k -> new HashSet<>()).add(rs.getString(2).toLowerCase());
                    }
                }
            }
            try (ResultSet rs = s.executeQuery("SELECT id, name FROM chain")) {
                while (rs.next()) {
                    nomChaine.put(rs.getLong(1), rs.getString(2));
                }
            }
        }

        // usage : job -> chaînes de ses étapes (ordre croissant)
        Map<Long, TreeSet<Long>> usage = new HashMap<>();
        try (Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT DISTINCT job_id, chain_id FROM chain_step")) {
            while (rs.next()) {
                usage.computeIfAbsent(rs.getLong(1), k -> new TreeSet<>()).add(rs.getLong(2));
            }
        }

        List<String> colonnesCopiees = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT * FROM job WHERE 1 = 0")) {
            ResultSetMetaData md = rs.getMetaData();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                String col = md.getColumnName(i);
                if (!List.of("id", "name", "chain_id", "copie_de").contains(col.toLowerCase())) {
                    colonnesCopiees.add(col);
                }
            }
        }
        String liste = String.join(", ", colonnesCopiees);

        int rattaches = 0;
        int copies = 0;
        List<Long> aSupprimer = new ArrayList<>();
        List<Long> sansEtapeSansProprietaire = new ArrayList<>();

        for (Map.Entry<Long, String> e : new ArrayList<>(nomJob.entrySet())) {
            long id = e.getKey();
            TreeSet<Long> chaines = usage.get(id);
            Long proprio = chaineJob.get(id);
            if (chaines == null || chaines.isEmpty()) {
                if (proprio == null) {
                    sansEtapeSansProprietaire.add(id);
                }
                continue;
            }
            if (proprio == null) {
                proprio = chaines.first();
                attribuer(c, id, proprio, e.getValue(), pris, nomChaine, nomJob, chaineJob);
                rattaches++;
            }
            for (long ch : chaines) {
                if (ch == proprio) {
                    continue;
                }
                long copie = copier(c, id, ch, liste, pris, nomChaine, nomJob.get(id));
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE chain_step SET job_id = ? WHERE job_id = ? AND chain_id = ?")) {
                    ps.setLong(1, copie);
                    ps.setLong(2, id);
                    ps.setLong(3, ch);
                    ps.executeUpdate();
                }
                copies++;
            }
        }

        // jobs sans propriétaire ni étape : rattachés (runs) ou supprimés. Ensembliste : la production en compte
        // ~90 000 (jobs de charge) ; une requête par job (dernier run, puis 4 suppressions) prenait des dizaines de
        // minutes et la sonde de démarrage tuait le pod. Chaîne du run le plus récent de chaque job : une seule lecture.
        Map<Long, Long> chaineDuDernierRun = new HashMap<>();
        if (!sansEtapeSansProprietaire.isEmpty()) {
            Set<Long> cherches = new HashSet<>(sansEtapeSansProprietaire);
            try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT r.job_id, p.chain_id FROM run r "
                    + "JOIN production p ON p.id = r.production_id ORDER BY r.id")) {
                while (rs.next()) {
                    long job = rs.getLong(1);
                    if (cherches.contains(job)) {
                        chaineDuDernierRun.put(job, rs.getLong(2)); // ordre croissant : le dernier lu est le plus récent
                    }
                }
            }
        }
        List<String> supprimes = new ArrayList<>();
        for (long id : sansEtapeSansProprietaire) {
            Long chaine = chaineDuDernierRun.get(id);
            if (chaine != null) {
                attribuer(c, id, chaine, nomJob.get(id), pris, nomChaine, nomJob, chaineJob);
                rattaches++;
            } else {
                aSupprimer.add(id);
            }
        }
        // suppressions par lots JDBC, chaque forme pour tous les jobs avant la suivante (copie_de vidé avant tout DELETE)
        enLots(c, "UPDATE job SET copie_de = NULL WHERE copie_de = ?", aSupprimer);
        enLots(c, "DELETE FROM job_ressource WHERE job_id = ?", aSupprimer);
        enLots(c, "DELETE FROM job_trigger WHERE target_type = 'JOB' AND target_id = ?", aSupprimer);
        enLots(c, "DELETE FROM job WHERE id = ?", aSupprimer);
        for (long id : aSupprimer) {
            supprimes.add(nomJob.get(id));
        }

        try (Statement s = c.createStatement()) {
            s.execute("ALTER TABLE job ALTER COLUMN chain_id SET NOT NULL");
            s.execute("ALTER TABLE job DROP COLUMN application_id");
        }

        if (rattaches + copies + supprimes.size() > 0) {
            StringBuilder d = new StringBuilder();
            d.append(rattaches).append(" job(s) sans propriétaire rattaché(s) à une application, ")
                    .append(copies).append(" copie(s) créée(s) pour les jobs partagés entre applications, ")
                    .append(supprimes.size()).append(" job(s) inutilisé(s) supprimé(s)");
            if (!supprimes.isEmpty()) {
                d.append(" : ");
                for (int i = 0; i < supprimes.size() && i < MAX_NOMS_AUDIT; i++) {
                    d.append(i == 0 ? "" : " ; ").append("« ").append(supprimes.get(i)).append(" »");
                }
                if (supprimes.size() > MAX_NOMS_AUDIT) {
                    d.append(" ; … (").append(supprimes.size() - MAX_NOMS_AUDIT).append(" autres)");
                }
            }
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (ts, action, target, who, details) "
                    + "VALUES (CURRENT_TIMESTAMP, 'MIGRATION_SANS_REGROUPEMENT', 'jobs', 'migration V43', ?)")) {
                ps.setString(1, d.toString());
                ps.executeUpdate();
            }
        }
    }

    /** Réécrit en {@code chainId} les cibles de sous-chaîne désignées par nom + code de l'ancien regroupement. */
    private static void reecrireSousChainesParNom(Connection c) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        List<Long> ids = new ArrayList<>();
        List<String> payloads = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(
                "SELECT id, task_payload FROM job WHERE type = 'SUB_CHAIN' AND task_payload IS NOT NULL")) {
            while (rs.next()) {
                ids.add(rs.getLong(1));
                payloads.add(rs.getString(2));
            }
        }
        List<String> laisses = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            try {
                JsonNode n = mapper.readTree(payloads.get(i));
                if (!(n instanceof ObjectNode objet) || !objet.path("chain").isTextual()
                        || !objet.path("application").isTextual()) {
                    continue;
                }
                List<Long> trouvees = new ArrayList<>();
                try (PreparedStatement ps = c.prepareStatement("SELECT ch.id FROM chain ch JOIN application a "
                        + "ON a.id = ch.application_id WHERE ch.name = ? AND a.code = ?")) {
                    ps.setString(1, objet.get("chain").asText());
                    ps.setString(2, objet.get("application").asText());
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            trouvees.add(rs.getLong(1));
                        }
                    }
                }
                if (trouvees.size() != 1) {
                    laisses.add("job " + ids.get(i) + " (" + (trouvees.isEmpty() ? "cible introuvable" : "cible ambiguë") + ")");
                    continue;
                }
                ObjectNode neuf = mapper.createObjectNode();
                neuf.put("chainId", trouvees.get(0));
                objet.fields().forEachRemaining(e -> {
                    if (!e.getKey().equals("chain") && !e.getKey().equals("application")) {
                        neuf.set(e.getKey(), e.getValue());
                    }
                });
                try (PreparedStatement ps = c.prepareStatement("UPDATE job SET task_payload = ? WHERE id = ?")) {
                    ps.setString(1, mapper.writeValueAsString(neuf));
                    ps.setLong(2, ids.get(i));
                    ps.executeUpdate();
                }
            } catch (Exception e) {
                // payload non JSON : laissé tel quel (la conception le signalera)
            }
        }
        if (!laisses.isEmpty()) {
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO audit_log (ts, action, target, who, details) "
                    + "VALUES (CURRENT_TIMESTAMP, 'MIGRATION_SANS_REGROUPEMENT', 'sous-chaines', 'migration V43', ?)")) {
                ps.setString(1, "Cibles de sous-chaîne par nom non réécrites en chainId, à corriger : " + String.join(" ; ", laisses));
                ps.executeUpdate();
            }
        }
    }

    /** Exécute la requête à un paramètre pour chaque id, par lots de 1000 (peu d'allers-retours). */
    private static void enLots(Connection c, String sql, List<Long> ids) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int n = 0;
            for (long id : ids) {
                ps.setLong(1, id);
                ps.addBatch();
                if (++n % 1000 == 0) {
                    ps.executeBatch();
                }
            }
            if (n % 1000 != 0) {
                ps.executeBatch();
            }
        }
    }

    /** Nom libre dans la chaîne (insensible à la casse) : le nom, puis « nom (chaîne) » ; null si les deux sont pris. */
    private static String nomLibre(String nom, long chaine, Map<Long, Set<String>> pris, Map<Long, String> nomChaine) {
        Set<String> p = pris.computeIfAbsent(chaine, k -> new HashSet<>());
        if (!p.contains(nom.toLowerCase())) {
            return nom;
        }
        String candidat = tronquer(nom, 60) + " (" + tronquer(nomChaine.getOrDefault(chaine, "?"), 60) + ")";
        return p.contains(candidat.toLowerCase()) ? null : candidat;
    }

    /** Rattache le job à la chaîne (nom rendu unique au besoin). */
    private static void attribuer(Connection c, long id, long chaine, String nom, Map<Long, Set<String>> pris,
                                  Map<Long, String> nomChaine, Map<Long, String> nomJob, Map<Long, Long> chaineJob)
            throws Exception {
        String final_ = nomLibre(nom, chaine, pris, nomChaine);
        if (final_ == null) {
            final_ = tronquer(nom, 100) + " #" + id;
        }
        try (PreparedStatement ps = c.prepareStatement("UPDATE job SET chain_id = ?, name = ? WHERE id = ?")) {
            ps.setLong(1, chaine);
            ps.setString(2, final_);
            ps.setLong(3, id);
            ps.executeUpdate();
        }
        pris.computeIfAbsent(chaine, k -> new HashSet<>()).add(final_.toLowerCase());
        nomJob.put(id, final_);
        chaineJob.put(id, chaine);
    }

    /** Copie complète du job pour une autre chaîne (colonnes et ressources) ; renvoie l'id de la copie. */
    private static long copier(Connection c, long original, long chaine, String colonnes, Map<Long, Set<String>> pris,
                               Map<Long, String> nomChaine, String nom) throws Exception {
        String libre = nomLibre(nom, chaine, pris, nomChaine);
        boolean provisoire = libre == null;
        String insere = provisoire ? "~" + original + "-" + chaine + "-" + System.nanoTime() : libre;
        long copie;
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO job (" + colonnes + ", name, chain_id, copie_de) SELECT "
                + colonnes + ", ?, ?, id FROM job WHERE id = ?", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, insere);
            ps.setLong(2, chaine);
            ps.setLong(3, original);
            ps.executeUpdate();
            try (ResultSet rs = ps.getGeneratedKeys()) {
                rs.next();
                copie = rs.getLong(1);
            }
        }
        if (provisoire) {
            insere = tronquer(nom, 100) + " #" + copie;
            try (PreparedStatement ps = c.prepareStatement("UPDATE job SET name = ? WHERE id = ?")) {
                ps.setString(1, insere);
                ps.setLong(2, copie);
                ps.executeUpdate();
            }
        }
        pris.computeIfAbsent(chaine, k -> new HashSet<>()).add(insere.toLowerCase());
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO job_ressource (job_id, ressource_id, quantite) "
                + "SELECT ?, ressource_id, quantite FROM job_ressource WHERE job_id = ?")) {
            ps.setLong(1, copie);
            ps.setLong(2, original);
            ps.executeUpdate();
        }
        return copie;
    }

    private static String tronquer(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
