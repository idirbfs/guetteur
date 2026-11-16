package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Recherche globale (menu latéral) : une requête SQL bornée par {@code LIMIT} par type d'objet, insensible à la casse
 * et aux accents, filtrée par les droits de lecture. Ne renvoie que des noms et des identifiants : jamais de valeur
 * de variable, de payload, d'URL ni de référence de secret (ces colonnes ne sont même pas sélectionnées).
 *
 * <p>Insensibilité aux accents : {@code translate(lower(colonne), ...)} côté SQL (fonction commune à H2 et PostgreSQL,
 * sans extension {@code unaccent}) et la même table de correspondance côté Java pour le texte cherché. Le motif
 * {@code LIKE '%q%'} ne peut pas utiliser d'index B-tree : le balayage de quelques dizaines de milliers de lignes
 * n'utilise pas d'index B-tree : sur PostgreSQL, la migration V24 crée des index GIN trigramme ({@code pg_trgm}) sur les
 * mêmes expressions {@code translate(lower(nom), ...)} (mesures avant/après dans {@code RechercheVolumePostgresTest}).
 */
@Service
public class RechercheService {

    public static final int LIMITE_PAR_DEFAUT = 20;
    public static final int LIMITE_MAX = 100;
    public static final int LONGUEUR_MIN = 2;

    private static final String ACCENTS = "àáâãäåçèéêëìíîïñòóôõöùúûüýÿœæÀÁÂÃÄÅÇÈÉÊËÌÍÎÏÑÒÓÔÕÖÙÚÛÜÝŒÆ";
    private static final String SANS_ACCENT = "aaaaaaceeeeiiiinooooouuuuyyoaaaaaaaceeeeiiiinooooouuuuyoa";

    public record Environnement(Long id, String code, String description) {
    }

    public record ApplicationTrouvee(Long id, String name, String groupe, Long environmentId) {
    }

    public record JobTrouve(Long id, String name, String type, Long applicationId, Long environmentId) {
    }

    public record ConnexionTrouvee(Long id, String name, String type, Long environmentId) {
    }

    public record CalendrierTrouve(Long id, String name, Long environmentId) {
    }

    public record VariableTrouvee(Long id, String name, String scope, Long scopeId, Long applicationId, Long environmentId) {
    }

    public record DeclencheurTrouve(Long id, Long targetId, Long applicationId, Long environmentId, String label) {
    }

    public record Resultat(String q, List<Environnement> environments, List<ApplicationTrouvee> applications,
                           List<JobTrouve> jobs, List<ConnexionTrouvee> connexions, List<CalendrierTrouve> calendars,
                           List<VariableTrouvee> variables, List<DeclencheurTrouve> triggers) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AppAuth auth;

    public RechercheService(NamedParameterJdbcTemplate jdbc, AppAuth auth) {
        this.jdbc = jdbc;
        this.auth = auth;
    }

    /** Minuscules sans accents : même transformation que {@code translate(lower(x), ...)} côté SQL. */
    static String normaliser(String texte) {
        StringBuilder sb = new StringBuilder(texte.length());
        for (char c : texte.toLowerCase().toCharArray()) {
            int i = ACCENTS.indexOf(c);
            sb.append(i >= 0 ? SANS_ACCENT.charAt(i) : c);
        }
        return sb.toString();
    }

    /** Expression SQL normalisée d'une colonne (celle des index trigramme de V24). */
    public static String sql(String colonne) {
        return "translate(lower(" + colonne + "), '" + ACCENTS + "', '" + SANS_ACCENT + "')";
    }

    /** Intersection de deux ensembles de codes d'application ({@code "*"} = tout). */
    static Set<String> inter(Set<String> a, Set<String> b) {
        if (a.contains("*")) {
            return b;
        }
        if (b.contains("*")) {
            return a;
        }
        Set<String> r = new HashSet<>(a);
        r.retainAll(b);
        return r;
    }

    private static String echapper(String s) {
        return s.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    @Transactional(readOnly = true)
    public Resultat rechercher(String q, int limite) {
        String brut = q == null ? "" : q.trim();
        if (brut.length() < LONGUEUR_MIN) {
            throw new IllegalArgumentException("La recherche doit contenir au moins " + LONGUEUR_MIN + " caractères");
        }
        if (limite < 1) {
            throw new IllegalArgumentException("limit doit être >= 1");
        }
        int lim = Math.min(limite, LIMITE_MAX);
        String n = normaliser(brut);

        Set<String> chaines = auth.applicationsLisibles(TypeDroit.CHAINE);
        boolean envGlobal = auth.possedeGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);

        List<Environnement> environnements = List.of();
        if (envGlobal || !chaines.isEmpty()) {
            String visible = envGlobal ? "1 = 1"
                    : "exists (select 1 from chain c " + jointure("c.application_id", chaines, "a")
                    + " where c.environment_id = t.id" + filtre(chaines, "a") + ")";
            environnements = jdbc.query(
                    "select * from (select e.id, e.code, e.description, " + sql("e.code") + " as n from environment e) t"
                            + " where n like :contient escape '!' and " + visible + ordre(),
                    params(n, lim, chaines), (rs, i) -> new Environnement(rs.getLong("id"), rs.getString("code"), rs.getString("description")));
        }

        List<ApplicationTrouvee> applications = chaines.isEmpty() ? List.of() : jdbc.query(
                "select * from (select c.id, c.name, c.groupe, c.environment_id, " + sql("c.name") + " as n, "
                        + sql("coalesce(c.groupe, '')") + " as g from chain c "
                        + jointure("c.application_id", chaines, "a") + " where 1 = 1" + filtre(chaines, "a") + ") t"
                        + " where (n like :contient escape '!' or g like :contient escape '!')" + ordre(),
                params(n, lim, chaines), (rs, i) -> new ApplicationTrouvee(rs.getLong("id"), rs.getString("name"), rs.getString("groupe"),
                        rs.getLong("environment_id")));

        // Jobs, connexions, calendriers, variables : tables volumineuses. Le filtre de droits est un semi-join sur
        // un petit ensemble (« in (select ...) »), le motif porte directement sur l'expression indexée dans la barrière « offset 0 rows » (index trigramme PostgreSQL, V24),
        // et la jointure sur la chaîne (environnement) ne se fait que sur les lignes retenues par le LIMIT.
        Set<String> codesJobs = inter(chaines, auth.applicationsLisibles(TypeDroit.JOB));
        List<JobTrouve> jobs = codesJobs.isEmpty() ? List.of() : jdbc.query(
                volumineux("s.id, s.name, s.type, s.chain_id", "job s", "s.type <> 'GATE' and s.chain_id is not null"
                        + droitsChaine("s.chain_id", codesJobs), "name", "t.type, t.chain_id, c.environment_id", "join chain c on c.id = t.chain_id"),
                params(n, lim, codesJobs), (rs, i) -> new JobTrouve(rs.getLong("id"), rs.getString("name"), rs.getString("type"),
                        rs.getLong("chain_id"), rs.getLong("environment_id")));

        Set<String> codesConnexions = auth.applicationsLisibles(TypeDroit.CONNEXION);
        List<ConnexionTrouvee> connexions = codesConnexions.isEmpty() ? List.of() : jdbc.query(
                volumineux("s.id, s.name, s.type, s.environment_id", "connexion s", "1 = 1" + droitsObjetEnvironnement("s.application_id", "s.environment_id", codesConnexions),
                        "name", "t.type, t.environment_id", ""),
                params(n, lim, codesConnexions), (rs, i) -> new ConnexionTrouvee(rs.getLong("id"), rs.getString("name"), rs.getString("type"),
                        (Long) rs.getObject("environment_id")));

        Set<String> codesCalendriers = auth.applicationsLisibles(TypeDroit.CALENDRIER);
        List<CalendrierTrouve> calendriers = codesCalendriers.isEmpty() ? List.of() : jdbc.query(
                volumineux("s.id, s.name, s.environment_id", "calendar s", "1 = 1" + droitsObjetEnvironnement("s.application_id", "s.environment_id", codesCalendriers),
                        "name", "t.environment_id", ""),
                params(n, lim, codesCalendriers), (rs, i) -> new CalendrierTrouve(rs.getLong("id"), rs.getString("name"),
                        (Long) rs.getObject("environment_id")));

        // Variables : seule la portée CHAIN (application) est renvoyée ; la portée APPLICATION est l'ancien
        // regroupement, copié en CHAIN par V21. Ni la valeur ni le drapeau secret ne sont sélectionnés.
        Set<String> codesVariables = inter(chaines, auth.applicationsLisibles(TypeDroit.VARIABLE));
        List<VariableTrouvee> variables = codesVariables.isEmpty() ? List.of() : jdbc.query(
                volumineux("s.id, s.name, s.scope, s.scope_id", "variable s", "s.scope = 'CHAIN'" + droitsChaine("s.scope_id", codesVariables),
                        "name", "t.scope, t.scope_id, c.environment_id", "join chain c on c.id = t.scope_id"),
                params(n, lim, codesVariables), (rs, i) -> new VariableTrouvee(rs.getLong("id"), rs.getString("name"), rs.getString("scope"),
                        rs.getLong("scope_id"), rs.getLong("scope_id"), rs.getLong("environment_id")));

        Set<String> codesDeclencheurs = inter(chaines, auth.applicationsLisibles(TypeDroit.DECLENCHEUR));
        List<DeclencheurTrouve> declencheurs = codesDeclencheurs.isEmpty() ? List.of() : jdbc.query(
                "select * from (select d.id, d.target_id, d.schedule_type, d.cron_expression, d.cycle_seconds, c.name as chain_name,"
                        + " c.environment_id, " + sql("c.name") + " as n, " + sql("coalesce(d.cron_expression, '')") + " as g"
                        + " from job_trigger d join chain c on c.id = d.target_id " + jointure("c.application_id", codesDeclencheurs, "a")
                        + " where d.target_type = 'CHAIN'" + filtre(codesDeclencheurs, "a") + ") t"
                        + " where (n like :contient escape '!' or g like :contient escape '!')" + ordre(),
                params(n, lim, codesDeclencheurs), (rs, i) -> new DeclencheurTrouve(rs.getLong("id"), rs.getLong("target_id"), rs.getLong("target_id"),
                        rs.getLong("environment_id"), etiquette(rs.getString("chain_name"), rs.getString("schedule_type"),
                                rs.getString("cron_expression"), (Integer) rs.getObject("cycle_seconds"))));

        return new Resultat(brut, environnements, applications, jobs, connexions, calendriers, variables, declencheurs);
    }

    /** Libellé lisible : « nom de l'application · cron 0 5 * * * », « · toutes les 300 s » ou « · manuel ». */
    static String etiquette(String chaine, String type, String cron, Integer cycle) {
        String quand = switch (type == null ? "" : type) {
            case "CRON" -> "cron " + cron;
            case "CYCLIC" -> "toutes les " + cycle + " s";
            case "MANUAL" -> "manuel";
            case "WEBHOOK" -> "webhook";
            default -> String.valueOf(type).toLowerCase();
        };
        return chaine + " · " + quand;
    }

    private static MapSqlParameterSource params(String n, int lim, Set<String> codes) {
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("q", n).addValue("pre", echapper(n) + "%").addValue("contient", "%" + echapper(n) + "%")
                .addValue("lim", lim);
        if (!codes.contains("*")) {
            // Trois sortes de portées : ancien regroupement (code), ENV:<code d'environnement>, APP:<id de chaîne>.
            List<String> anciens = new ArrayList<>();
            List<String> environnements = new ArrayList<>();
            List<Long> chaines = new ArrayList<>();
            for (String code : codes) {
                if (code.startsWith(CodeDroit.PREFIXE_ENVIRONNEMENT)) {
                    environnements.add(code.substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length()));
                } else if (code.startsWith(CodeDroit.PREFIXE_APPLICATION)) {
                    try {
                        chaines.add(Long.parseLong(code.substring(CodeDroit.PREFIXE_APPLICATION.length())));
                    } catch (NumberFormatException e) {
                        // portée mal formée : ignorée (aucun accès)
                    }
                } else {
                    anciens.add(code);
                }
            }
            // Listes jamais vides (« in () » est invalide) : valeurs qui ne correspondent à rien.
            p.addValue("codes", anciens.isEmpty() ? List.of("") : anciens);
            p.addValue("envs", environnements.isEmpty() ? List.of("") : environnements);
            p.addValue("apps", chaines.isEmpty() ? List.of(-1L) : chaines);
        }
        return p;
    }

    /**
     * Jointures pour le filtre de droits d'une chaîne {@code c} : ancien regroupement (alias {@code alias}) et
     * environnement (alias {@code alias_e}) ; externes, une chaîne pouvant n'avoir ni l'un ni l'autre.
     */
    private static String jointure(String colonne, Set<String> codes, String alias) {
        String chaine = colonne.substring(0, colonne.indexOf('.'));
        String jointures = "left join application " + alias + " on " + alias + ".id = " + colonne;
        return codes.contains("*") ? jointures
                : jointures + " left join environment " + alias + "_e on " + alias + "_e.id = " + chaine + ".environment_id";
    }

    /** Droit sur la chaîne {@code c} jointe par {@link #jointure} : ancien regroupement, environnement ou application. */
    private static String filtre(Set<String> codes, String alias) {
        return codes.contains("*") ? "" : " and (" + alias + ".code in (:codes) or " + alias + "_e.code in (:envs) or c.id in (:apps))";
    }

    /** Droit de lecture sur la chaîne désignée par {@code colonne} (vide quand tout est lisible). */
    private static String droitsChaine(String colonne, Set<String> codes) {
        return codes.contains("*") ? "" : " and " + colonne + " in (select c.id from chain c " + jointure("c.application_id", codes, "a")
                + " where 1 = 1" + filtre(codes, "a") + ")";
    }

    /** Objet d'environnement (connexion, calendrier) : son ancien regroupement ou son environnement. */
    private static String droitsObjetEnvironnement(String colonneApplication, String colonneEnvironnement, Set<String> codes) {
        return codes.contains("*") ? "" : " and (" + colonneApplication + " in (select a.id from application a where a.code in (:codes))"
                + " or " + colonneEnvironnement + " in (select e.id from environment e where e.code in (:envs)))";
    }

    /**
     * Requête sur une table volumineuse : {@code colonnes} lues sous l'alias {@code s} (dont id et name), filtre,
     * puis motif et tri par pertinence + LIMIT, puis (sur les seules lignes retenues) les colonnes {@code sortie}
     * et la jointure {@code jointure} sous l'alias {@code t}/{@code c}.
     */
    private static String volumineux(String colonnes, String table, String filtre, String nom, String sortie, String jointure) {
        String rang = "case when %1$s.n = :q then 0 when %1$s.n like :pre escape '!' then 1 else 2 end, %1$s.n, %1$s.id";
        // le motif est dans le WHERE de la table, sur l'expression indexée (index trigramme V24), à l'intérieur de la barrière
        // « offset 0 » : l'index sert au balayage de la table, et la barrière garde la jointure après le LIMIT
        String normalise = sql("s." + nom);
        return "select t.id, t.name, " + sortie + " from (select u.* from (select " + colonnes + ", " + normalise + " as n from "
                + table + " where " + filtre + " and " + normalise + " like :contient escape '!' offset 0 rows) u order by "
                + rang.formatted("u") + " limit :lim) t " + jointure + " order by " + rang.formatted("t");
    }

    private static String ordre() {
        return " order by case when n = :q then 0 when n like :pre escape '!' then 1 else 2 end, n, id limit :lim";
    }
}
