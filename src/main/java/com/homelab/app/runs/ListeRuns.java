package com.homelab.app.runs;

import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.web.AppAuth;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Liste des runs : SQL paramétré (JdbcTemplate), tri décroissant sur (clé, id), pagination par curseur (pas de
 * {@code count(*)} global : on lit {@code taille + 1} lignes pour savoir s'il y en a une suivante).
 *
 * <p>Période : tri {@code debut} sur {@code started_at} dans {@code [du, au[} (colonne nue, index
 * {@code idx_run_started_at}) ; les runs jamais démarrés (sautés) n'y figurent pas, seul le tri {@code fin} (période sur
 * {@code ended_at}) les liste. Tris durée et retard : les lignes
 * sans valeur passent en dernier (clé -1).
 */
@Component
public class ListeRuns {

    public static final int TAILLE_DEFAUT = 50;
    public static final int TAILLE_MAX = 200;
    private static final int LONGUEUR_EXTRAIT = 200;

    /** Tris admis (toujours décroissants). */
    public enum Tri {
        DEBUT("debut", "r.started_at", true),
        FIN("fin", "r.ended_at", true),
        DUREE("duree", "coalesce(" + FiltresRuns.DUREE_MS + ", -1)", false),
        RETARD("retard", "coalesce(r.retard_ms, -1)", false);

        final String nom;
        final String cle;
        final boolean instant;

        Tri(String nom, String cle, boolean instant) {
            this.nom = nom;
            this.cle = cle;
            this.instant = instant;
        }

        public static Tri depuis(String valeur) {
            if (valeur == null || valeur.isBlank()) {
                return DEBUT;
            }
            for (Tri t : values()) {
                if (t.nom.equals(valeur.trim())) {
                    return t;
                }
            }
            throw new RequeteInvalide("« tri » invalide : debut, fin, duree ou retard attendu");
        }
    }

    /** Une page de runs et le curseur de la suivante (nul s'il n'y en a pas). */
    public record PageRuns(List<RunLigne> lignes, String suivant) {
    }

    private static final String SELECT = "select r.id, r.production_id, p.date_production, ch.id as chaine_id, ch.name as chaine,"
            + " e.code as environnement, j.id as job_id, j.name as job, j.type as type,"
            + " r.status, r.attempt, r.started_at, r.ended_at, r.retard_ms, r.exit_code, ag.nom as agent, r.instance_id,"
            + " substring(r.details, 1, " + LONGUEUR_EXTRAIT + ") as extrait, ";
    private static final String FROM = " from run r"
            + " join production p on p.id = r.production_id"
            + " join chain ch on ch.id = p.chain_id"
            + " join environment e on e.id = ch.environment_id"
            + " join job j on j.id = r.job_id"
            + " left join agent ag on ag.id = r.agent_id";

    private final JdbcTemplate jdbc;
    private final ListeRunsMagasin magasin;

    public ListeRuns(JdbcTemplate jdbc, ListeRunsMagasin magasin) {
        this.jdbc = jdbc;
        this.magasin = magasin;
    }

    /** Valide la taille demandée (1..200, défaut 50) ; {@link IllegalArgumentException} (400) sinon. */
    public static int taille(Integer demandee) {
        if (demandee == null) {
            return TAILLE_DEFAUT;
        }
        if (demandee < 1 || demandee > TAILLE_MAX) {
            throw new RequeteInvalide("« taille » doit être comprise entre 1 et " + TAILLE_MAX);
        }
        return demandee;
    }

    /** Requête SQL de la liste et ses paramètres (visible du paquet pour les tests de plan d'exécution). */
    record Requete(String sql, List<Object> params) {
    }

    public PageRuns lire(FiltresRuns filtres, Tri tri, int taille, String curseur, AppAuth.Acces acces) {
        if (magasin.actif()) {
            return lireAvecMagasin(filtres, tri, taille, curseur, acces);
        }
        Requete q = requete(filtres, tri, taille, curseur, acces);
        List<Object[]> brut = jdbc.query(q.sql(), (rs, i) -> new Object[]{ligne(rs), cle(rs, tri)}, q.params().toArray());
        return page(brut, tri, taille);
    }

    /**
     * Mode redis : les runs des productions du magasin (Redis l'emporte) et ceux de l'archive postgres, fusionnés dans l'ordre
     * du tri. L'archive est relue par curseur tant que les lignes masquées par le magasin laissent la page incomplète.
     */
    private PageRuns lireAvecMagasin(FiltresRuns filtres, Tri tri, int taille, String curseur, AppAuth.Acces acces) {
        Comparable<?> cleCurseur = null;
        Long idCurseur = null;
        if (curseur != null && !curseur.isBlank()) {
            Curseur c = Curseur.decoder(curseur, tri.nom);
            cleCurseur = tri.instant ? (Comparable<?>) parseInstant(c.cle()) : (Comparable<?>) parseLong(c.cle());
            idCurseur = c.id();
        }
        ListeRunsMagasin.Part part = magasin.lire(filtres, tri, taille + 1, cleCurseur, idCurseur, acces);
        List<RunLigne> archive = new ArrayList<>();
        String suite = curseur;
        boolean epuisee = false;
        while (archive.size() < taille + 1 && !epuisee) {
            Requete q = requete(filtres, tri, taille, suite, acces);
            List<Object[]> brut = jdbc.query(q.sql(), (rs, i) -> new Object[]{ligne(rs), cle(rs, tri)}, q.params().toArray());
            for (Object[] o : brut) {
                RunLigne l = (RunLigne) o[0];
                if (!part.productions().contains(l.productionId())) {
                    archive.add(l);
                }
            }
            if (brut.size() < taille + 1) {
                epuisee = true;
            } else {
                Object[] derniere = brut.get(brut.size() - 1);
                suite = new Curseur(tri.nom, (String) derniere[1], ((RunLigne) derniere[0]).id()).encoder();
            }
        }
        List<RunLigne> toutes = new ArrayList<>(archive);
        toutes.addAll(part.lignes());
        toutes.sort((a, b) -> {
            int c = ListeRunsMagasin.comparer(cleDe(b, tri), cleDe(a, tri));
            return c != 0 ? c : Long.compare(b.id(), a.id());
        });
        List<Object[]> brut = new ArrayList<>();
        for (RunLigne l : toutes.subList(0, Math.min(toutes.size(), taille + 1))) {
            brut.add(new Object[]{l, cleDe(l, tri).toString()});
        }
        return page(brut, tri, taille);
    }

    /** Clé de tri d'une ligne (même valeur que la colonne SQL de {@link Tri#cle}). */
    private static Comparable<?> cleDe(RunLigne l, Tri tri) {
        return switch (tri) {
            case DEBUT -> l.debut();
            case FIN -> l.fin();
            case DUREE -> l.dureeMs() == null ? -1L : l.dureeMs();
            case RETARD -> l.retardMs() == null ? -1L : l.retardMs();
        };
    }

    Requete requete(FiltresRuns filtres, Tri tri, int taille, String curseur, AppAuth.Acces acces) {
        StringBuilder where = new StringBuilder(" where ");
        List<Object> params = new ArrayList<>();
        Timestamp du = Timestamp.from(filtres.du());
        Timestamp au = Timestamp.from(filtres.au());
        if (tri == Tri.FIN) {
            where.append("(r.ended_at >= ? and r.ended_at < ?)");
            params.add(du);
            params.add(au);
        } else {
            where.append("(r.started_at is not null and r.started_at >= ? and r.started_at < ?)");
            params.add(du);
            params.add(au);
        }
        filtres.sql(where, params);
        filtres.sqlListe(where, params);
        FiltresRuns.restreindre(acces, where, params, FiltresRuns.Colonnes.RUN);
        if (curseur != null && !curseur.isBlank()) {
            Curseur c = Curseur.decoder(curseur, tri.nom);
            Object cle = tri.instant ? (Object) Timestamp.from(parseInstant(c.cle())) : (Object) parseLong(c.cle());
            where.append(" and (").append(tri.cle).append(" < ? or (").append(tri.cle).append(" = ? and r.id < ?))");
            params.add(cle);
            params.add(cle);
            params.add(c.id());
        }
        String sql = SELECT + tri.cle + " as cle" + FROM + where + " order by " + tri.cle + " desc, r.id desc limit ?";
        params.add(taille + 1);
        return new Requete(sql, params);
    }

    private PageRuns page(List<Object[]> brut, Tri tri, int taille) {
        boolean suite = brut.size() > taille;
        List<Object[]> page = suite ? brut.subList(0, taille) : brut;
        List<RunLigne> lignes = new ArrayList<>(page.size());
        for (Object[] o : page) {
            lignes.add((RunLigne) o[0]);
        }
        String suivant = null;
        if (suite) {
            suivant = new Curseur(tri.nom, (String) page.get(page.size() - 1)[1], lignes.get(lignes.size() - 1).id()).encoder();
        }
        return new PageRuns(lignes, suivant);
    }

    private static Instant parseInstant(String s) {
        try {
            return Instant.parse(s);
        } catch (RuntimeException e) {
            throw new RequeteInvalide("« curseur » invalide");
        }
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new RequeteInvalide("« curseur » invalide");
        }
    }

    private static String cle(ResultSet rs, Tri tri) throws SQLException {
        return tri.instant ? rs.getTimestamp("cle").toInstant().toString() : String.valueOf(rs.getLong("cle"));
    }

    private static RunLigne ligne(ResultSet rs) throws SQLException {
        Instant debut = instant(rs.getTimestamp("started_at"));
        Instant fin = instant(rs.getTimestamp("ended_at"));
        Long duree = debut != null && fin != null ? Duration.between(debut, fin).toMillis() : null;
        long retard = rs.getLong("retard_ms");
        Long retardMs = rs.wasNull() ? null : retard;
        int sortie = rs.getInt("exit_code");
        Integer codeSortie = rs.wasNull() ? null : sortie;
        return new RunLigne(rs.getLong("id"), rs.getLong("production_id"), rs.getObject("date_production", java.time.LocalDate.class),
                rs.getLong("chaine_id"), rs.getString("chaine"), rs.getString("environnement"),
                rs.getLong("job_id"), rs.getString("job"), rs.getString("type"), rs.getString("status"),
                rs.getInt("attempt"), debut, fin, duree, retardMs, codeSortie, rs.getString("agent"),
                rs.getString("instance_id"), rs.getString("extrait"));
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
