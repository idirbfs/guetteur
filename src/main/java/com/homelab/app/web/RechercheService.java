package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.scheduler.UtilisationsService;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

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
    /** Une lettre suffit (suggestions à la frappe, #283) ; une recherche vide reste refusée. */
    public static final int LONGUEUR_MIN = 1;

    private static final String ACCENTS = "àáâãäåçèéêëìíîïñòóôõöùúûüýÿœæÀÁÂÃÄÅÇÈÉÊËÌÍÎÏÑÒÓÔÕÖÙÚÛÜÝŒÆ";
    private static final String SANS_ACCENT = "aaaaaaceeeeiiiinooooouuuuyyoaaaaaaaceeeeiiiinooooouuuuyoa";

    public record Environnement(Long id, String code, String description) {
    }

    public record ApplicationTrouvee(Long id, String name, Long environmentId) {
    }

    public record JobTrouve(Long id, String name, String type, Long applicationId, Long environmentId) {
    }

    /**
     * Objet partageable trouvé (#283) : {@code environmentId} = environnement propriétaire (nul si global ou partagé) ;
     * {@code environnements} = codes des environnements qui l'utilisent (« utilisé par », applications lisibles seulement).
     */
    public record ConnexionTrouvee(Long id, String name, String type, Long environmentId, List<String> environnements) {
    }

    public record CalendrierTrouve(Long id, String name, String type, Long environmentId, List<String> environnements) {
    }

    public record RessourceTrouvee(Long id, String name, String type, Long environmentId, List<String> environnements) {
    }

    /** Agent trouvé : global par nature (pas de propriétaire), {@code environnements} = ceux dont des jobs l'utilisent. */
    public record AgentTrouve(Long id, String name, List<String> environnements) {
    }

    public record VariableTrouvee(Long id, String name, String scope, Long scopeId, Long applicationId, Long environmentId) {
    }

    public record DeclencheurTrouve(Long id, Long targetId, Long applicationId, Long environmentId, String label) {
    }

    /**
     * {@code totaux} : nombre de correspondances par catégorie (clés = noms des catégories), pour afficher « +12 autres » ;
     * {@code limit} s'applique à chaque catégorie, pas aux totaux.
     */
    public record Resultat(String q, List<Environnement> environments, List<ApplicationTrouvee> applications,
                           List<JobTrouve> jobs, List<ConnexionTrouvee> connexions, List<CalendrierTrouve> calendars,
                           List<VariableTrouvee> variables, List<DeclencheurTrouve> triggers,
                           List<RessourceTrouvee> ressources, List<AgentTrouve> agents, Map<String, Long> totaux) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AppAuth auth;
    private final UtilisationsService utilisations;

    public RechercheService(NamedParameterJdbcTemplate jdbc, AppAuth auth, UtilisationsService utilisations) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.utilisations = utilisations;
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
            throw new RequeteInvalide("La recherche doit contenir au moins " + LONGUEUR_MIN + " caractères");
        }
        if (limite < 1) {
            throw new RequeteInvalide("limit doit être >= 1");
        }
        int lim = Math.min(limite, LIMITE_MAX);
        String n = normaliser(brut);

        Set<String> chaines = auth.applicationsLisibles(TypeDroit.CHAINE);
        boolean envGlobal = auth.possedeGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);
        Map<String, Long> totaux = new LinkedHashMap<>();

        List<Environnement> environnements = List.of();
        totaux.put("environments", 0L);
        if (envGlobal || !chaines.isEmpty()) {
            String visible = envGlobal ? "1 = 1"
                    : "exists (select 1 from chain c " + jointure("c", chaines, "a")
                    + " where c.environment_id = t.id" + filtre(chaines, "a") + ")";
            String base = "(select e.id, e.code, e.description, " + sql("e.code") + " as n from environment e) t"
                    + " where n like :contient escape '!' and " + visible;
            environnements = jdbc.query("select * from " + base + ordre(),
                    params(n, lim, chaines), (rs, i) -> new Environnement(rs.getLong("id"), rs.getString("code"), rs.getString("description")));
            totaux.put("environments", total(environnements.size(), lim, "select count(*) from " + base, params(n, lim, chaines)));
        }

        List<ApplicationTrouvee> applications = List.of();
        totaux.put("applications", 0L);
        if (!chaines.isEmpty()) {
            String base = "(select c.id, c.name, c.environment_id, " + sql("c.name") + " as n from chain c "
                    + jointure("c", chaines, "a") + " where 1 = 1" + filtre(chaines, "a") + ") t where n like :contient escape '!'";
            applications = jdbc.query("select * from " + base + ordre(),
                    params(n, lim, chaines), (rs, i) -> new ApplicationTrouvee(rs.getLong("id"), rs.getString("name"),
                            rs.getLong("environment_id")));
            totaux.put("applications", total(applications.size(), lim, "select count(*) from " + base, params(n, lim, chaines)));
        }

        // Jobs, variables : tables volumineuses. Le filtre de droits est un semi-join sur un petit ensemble
        // (« in (select ...) »), le motif porte directement sur l'expression indexée dans la barrière « offset 0 rows »
        // (index trigramme PostgreSQL, V24), et la jointure sur la chaîne (environnement) ne se fait que sur les lignes
        // retenues par le LIMIT.
        Set<String> codesJobs = inter(chaines, auth.applicationsLisibles(TypeDroit.JOB));
        String filtreJobs = "s.type <> 'GATE' and s.chain_id is not null" + droitsChaine("s.chain_id", codesJobs);
        List<JobTrouve> jobs = List.of();
        totaux.put("jobs", 0L);
        if (!codesJobs.isEmpty()) {
            jobs = jdbc.query(volumineux("s.id, s.name, s.type, s.chain_id", "job s", filtreJobs, "name",
                            "t.type, t.chain_id, c.environment_id", "join chain c on c.id = t.chain_id"),
                    params(n, lim, codesJobs), (rs, i) -> new JobTrouve(rs.getLong("id"), rs.getString("name"), rs.getString("type"),
                            rs.getLong("chain_id"), rs.getLong("environment_id")));
            totaux.put("jobs", total(jobs.size(), lim, comptage("job s", filtreJobs, "name"), params(n, lim, codesJobs)));
        }

        // Connexions, calendriers, ressources (#281, #283) : propriétaire facultatif, partage par environnement, objets
        // globaux ; les agents sont globaux par nature. Chaque objet porte les codes des environnements qui l'utilisent.
        AppAuth.Acces lecturesChaines = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        java.util.function.BiPredicate<Long, String> lisible = (c, code) -> lecturesChaines.permet(c, code);
        boolean voitUnEnvironnement = envGlobal || !chaines.isEmpty();

        List<ConnexionTrouvee> connexions = List.of();
        totaux.put("connexions", 0L);
        Visibilite vc = visibilite(TypeDroit.CONNEXION, "connexion", "connexion_id", chaines, voitUnEnvironnement);
        if (vc != null) {
            connexions = jdbc.query(volumineux("s.id, s.name, s.type, s.environment_id", "connexion s", "1 = 1" + vc.sql(), "name",
                            "t.type, t.environment_id", ""), vc.params(params(n, lim, Set.of("*"))),
                    (rs, i) -> new ConnexionTrouvee(rs.getLong("id"), rs.getString("name"), rs.getString("type"),
                            (Long) rs.getObject("environment_id"), null));
            totaux.put("connexions", total(connexions.size(), lim, comptage("connexion s", "1 = 1" + vc.sql(), "name"),
                    vc.params(params(n, lim, Set.of("*")))));
            Map<Long, List<String>> codes = utilisations.codesEnvironnements(UtilisationsService.Type.CONNEXION,
                    connexions.stream().map(ConnexionTrouvee::id).toList(), lisible);
            connexions = connexions.stream().map(c -> new ConnexionTrouvee(c.id(), c.name(), c.type(), c.environmentId(),
                    codes.getOrDefault(c.id(), List.of()))).toList();
        }

        List<CalendrierTrouve> calendriers = List.of();
        totaux.put("calendars", 0L);
        Visibilite vk = visibilite(TypeDroit.CALENDRIER, "calendar", "calendar_id", chaines, voitUnEnvironnement);
        if (vk != null) {
            calendriers = jdbc.query(volumineux("s.id, s.name, s.kind, s.environment_id", "calendar s", "1 = 1" + vk.sql(), "name",
                            "t.kind, t.environment_id", ""), vk.params(params(n, lim, Set.of("*"))),
                    (rs, i) -> new CalendrierTrouve(rs.getLong("id"), rs.getString("name"), rs.getString("kind"),
                            (Long) rs.getObject("environment_id"), null));
            totaux.put("calendars", total(calendriers.size(), lim, comptage("calendar s", "1 = 1" + vk.sql(), "name"),
                    vk.params(params(n, lim, Set.of("*")))));
            Map<Long, List<String>> codes = utilisations.codesEnvironnements(UtilisationsService.Type.CALENDRIER,
                    calendriers.stream().map(CalendrierTrouve::id).toList(), lisible);
            calendriers = calendriers.stream().map(c -> new CalendrierTrouve(c.id(), c.name(), c.type(), c.environmentId(),
                    codes.getOrDefault(c.id(), List.of()))).toList();
        }

        List<RessourceTrouvee> ressources = List.of();
        totaux.put("ressources", 0L);
        Visibilite vr = visibilite(TypeDroit.RESSOURCE, "ressource", "ressource_id", chaines, voitUnEnvironnement);
        if (vr != null) {
            ressources = jdbc.query(volumineux("s.id, s.name, s.type, s.environment_id", "ressource s", "1 = 1" + vr.sql(), "name",
                            "t.type, t.environment_id", ""), vr.params(params(n, lim, Set.of("*"))),
                    (rs, i) -> new RessourceTrouvee(rs.getLong("id"), rs.getString("name"), rs.getString("type"),
                            (Long) rs.getObject("environment_id"), null));
            totaux.put("ressources", total(ressources.size(), lim, comptage("ressource s", "1 = 1" + vr.sql(), "name"),
                    vr.params(params(n, lim, Set.of("*")))));
            Map<Long, List<String>> codes = utilisations.codesEnvironnements(UtilisationsService.Type.RESSOURCE,
                    ressources.stream().map(RessourceTrouvee::id).toList(), lisible);
            ressources = ressources.stream().map(r -> new RessourceTrouvee(r.id(), r.name(), r.type(), r.environmentId(),
                    codes.getOrDefault(r.id(), List.of()))).toList();
        }

        List<AgentTrouve> agents = List.of();
        totaux.put("agents", 0L);
        if (auth.possedeGlobal(TypeDroit.AGENT, ActionDroit.READ)) {
            agents = jdbc.query(volumineux("s.id, s.nom as name", "agent s", "1 = 1", "nom", "", ""),
                    params(n, lim, Set.of("*")), (rs, i) -> new AgentTrouve(rs.getLong("id"), rs.getString("name"), null));
            totaux.put("agents", total(agents.size(), lim, comptage("agent s", "1 = 1", "nom"), params(n, lim, Set.of("*"))));
            Map<Long, List<String>> codes = utilisations.codesEnvironnements(UtilisationsService.Type.AGENT,
                    agents.stream().map(AgentTrouve::id).toList(), lisible);
            agents = agents.stream().map(a -> new AgentTrouve(a.id(), a.name(), codes.getOrDefault(a.id(), List.of()))).toList();
        }

        // Variables : portée CHAIN (application). Ni la valeur ni le drapeau secret ne sont sélectionnés.
        Set<String> codesVariables = inter(chaines, auth.applicationsLisibles(TypeDroit.VARIABLE));
        String filtreVariables = "s.scope = 'CHAIN'" + droitsChaine("s.scope_id", codesVariables);
        List<VariableTrouvee> variables = List.of();
        totaux.put("variables", 0L);
        if (!codesVariables.isEmpty()) {
            variables = jdbc.query(volumineux("s.id, s.name, s.scope, s.scope_id", "variable s", filtreVariables,
                            "name", "t.scope, t.scope_id, c.environment_id", "join chain c on c.id = t.scope_id"),
                    params(n, lim, codesVariables), (rs, i) -> new VariableTrouvee(rs.getLong("id"), rs.getString("name"), rs.getString("scope"),
                            rs.getLong("scope_id"), rs.getLong("scope_id"), rs.getLong("environment_id")));
            totaux.put("variables", total(variables.size(), lim, comptage("variable s", filtreVariables, "name"),
                    params(n, lim, codesVariables)));
        }

        Set<String> codesDeclencheurs = inter(chaines, auth.applicationsLisibles(TypeDroit.DECLENCHEUR));
        List<DeclencheurTrouve> declencheurs = List.of();
        totaux.put("triggers", 0L);
        if (!codesDeclencheurs.isEmpty()) {
            String base = "(select d.id, d.target_id, d.schedule_type, d.cron_expression, d.cycle_seconds, c.name as chain_name,"
                    + " c.environment_id, " + sql("c.name") + " as n, " + sql("coalesce(d.cron_expression, '')") + " as g"
                    + " from job_trigger d join chain c on c.id = d.target_id " + jointure("c", codesDeclencheurs, "a")
                    + " where d.target_type = 'CHAIN'" + filtre(codesDeclencheurs, "a") + ") t"
                    + " where n like :contient escape '!'";
            declencheurs = jdbc.query("select * from " + base + ordre(),
                    params(n, lim, codesDeclencheurs), (rs, i) -> new DeclencheurTrouve(rs.getLong("id"), rs.getLong("target_id"), rs.getLong("target_id"),
                            rs.getLong("environment_id"), etiquette(rs.getString("chain_name"), rs.getString("schedule_type"),
                                    rs.getString("cron_expression"), (Integer) rs.getObject("cycle_seconds"))));
            totaux.put("triggers", total(declencheurs.size(), lim, "select count(*) from " + base, params(n, lim, codesDeclencheurs)));
        }

        return new Resultat(brut, environnements, applications, jobs, connexions, calendriers, variables, declencheurs,
                ressources, agents, totaux);
    }

    /** Total d'une catégorie : exact sans requête quand la liste n'a pas atteint la limite, sinon compté. */
    private long total(int retenus, int lim, String sqlComptage, MapSqlParameterSource params) {
        if (retenus < lim) {
            return retenus;
        }
        Long n = jdbc.queryForObject(sqlComptage, params, Long.class);
        return n == null ? retenus : n;
    }

    /** Comptage des lignes d'une table volumineuse qui satisfont le filtre et le motif (mêmes conditions que {@link #volumineux}). */
    private static String comptage(String table, String filtre, String nom) {
        return "select count(*) from " + table + " where " + filtre + " and " + sql("s." + nom) + " like :contient escape '!'";
    }

    /** Condition de visibilité des objets partageables et paramètres de la portée d'environnements lisibles. */
    private record Visibilite(String sql, List<String> environnements) {
        MapSqlParameterSource params(MapSqlParameterSource p) {
            return environnements.isEmpty() ? p : p.addValue("visEnvs", environnements);
        }
    }

    /**
     * Objets partageables lisibles (#283), même règle que {@link AppAuth.LectureObjets} : tout avec le droit global du
     * type ; sinon l'objet d'un environnement visible (droit du type ou lecture d'application dans cet environnement) ou
     * partagé avec un tel environnement ; un objet global (ni propriétaire ni partage) l'est de qui voit un environnement.
     * Nul : rien n'est lisible (aucune requête).
     */
    private Visibilite visibilite(TypeDroit type, String table, String colonnePartage, Set<String> chaines, boolean voitUnEnvironnement) {
        if (!auth.isEnabled() || auth.possedeGlobal(type, ActionDroit.READ)) {
            return new Visibilite("", List.of());
        }
        Set<String> envs = new HashSet<>();
        for (String code : auth.applicationsLisibles(type)) {
            if (code.startsWith(CodeDroit.PREFIXE_ENVIRONNEMENT)) {
                envs.add(code.substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length()));
            }
        }
        for (String code : chaines) {
            if (code.startsWith(CodeDroit.PREFIXE_ENVIRONNEMENT)) {
                envs.add(code.substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length()));
            }
        }
        if (envs.isEmpty() && !voitUnEnvironnement) {
            return null;
        }
        String visibles = "select e.id from environment e where e.code in (:visEnvs)";
        StringBuilder sb = new StringBuilder(" and (1 = 0");
        if (!envs.isEmpty()) {
            sb.append(" or s.environment_id in (").append(visibles).append(")")
                    .append(" or exists (select 1 from ").append(table).append("_partage p where p.").append(colonnePartage)
                    .append(" = s.id and p.environment_id in (").append(visibles).append("))");
        }
        if (voitUnEnvironnement) {
            sb.append(" or (s.environment_id is null and not exists (select 1 from ").append(table).append("_partage q where q.")
                    .append(colonnePartage).append(" = s.id))");
        }
        return new Visibilite(sb.append(")").toString(), List.copyOf(envs));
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
            // Deux sortes de portées : ENV:<code d'environnement> et APP:<id de chaîne>.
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
                }
            }
            // Listes jamais vides (« in () » est invalide) : valeurs qui ne correspondent à rien.
            p.addValue("envs", environnements.isEmpty() ? List.of("") : environnements);
            p.addValue("apps", chaines.isEmpty() ? List.of(-1L) : chaines);
        }
        return p;
    }

    /**
     * Jointure pour le filtre de droits d'une chaîne d'alias {@code chaine} : son environnement (alias {@code alias_e}) ;
     * externe, une chaîne pouvant n'en avoir aucun. Vide quand tout est lisible.
     */
    private static String jointure(String chaine, Set<String> codes, String alias) {
        return codes.contains("*") ? "" : " left join environment " + alias + "_e on " + alias + "_e.id = " + chaine + ".environment_id";
    }

    /** Droit sur la chaîne {@code c} jointe par {@link #jointure} : environnement ou application. */
    private static String filtre(Set<String> codes, String alias) {
        return codes.contains("*") ? "" : " and (" + alias + "_e.code in (:envs) or c.id in (:apps))";
    }

    /** Droit de lecture sur la chaîne désignée par {@code colonne} (vide quand tout est lisible). */
    private static String droitsChaine(String colonne, Set<String> codes) {
        return codes.contains("*") ? "" : " and " + colonne + " in (select c.id from chain c " + jointure("c", codes, "a")
                + " where 1 = 1" + filtre(codes, "a") + ")";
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
        return "select t.id, t.name" + (sortie.isBlank() ? "" : ", " + sortie) + " from (select u.* from (select " + colonnes + ", " + normalise + " as n from "
                + table + " where " + filtre + " and " + normalise + " like :contient escape '!' offset 0 rows) u order by "
                + rang.formatted("u") + " limit :lim) t " + jointure + " order by " + rang.formatted("t");
    }

    private static String ordre() {
        return " order by case when n = :q then 0 when n like :pre escape '!' then 1 else 2 end, n, id limit :lim";
    }
}
