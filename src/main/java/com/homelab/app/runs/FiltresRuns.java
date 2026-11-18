package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.web.AppAuth;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Filtres de la page Runs (contrat : {@code docs/superpowers/plans/2026-11-18-page-runs-contrat.md}).
 * Deux familles : les filtres de DIMENSION ({@link #sql}), que les statistiques appliquent aussi, et les filtres de LISTE
 * seule ({@link #sqlListe}), ignorés des statistiques et cités par {@link #filtresDeListeActifs()}.
 *
 * <p>Toute valeur utilisateur passe par un paramètre de requête ({@code ?}) : jamais de concaténation de valeur.
 */
public record FiltresRuns(
        Instant du, Instant au,
        List<RunStatus> statuts, List<JobType> types, List<String> applications, List<String> environnements,
        List<Long> chaines, List<Long> jobs, List<Long> agents, List<String> instances,
        Integer codeSortie, Integer tentativesMin, Long dureeMin, Long dureeMax, Long retardMin,
        String texte, String detailsTexte, boolean forces, boolean orphelins) {

    /** Au-delà de cette période, la recherche dans les détails est refusée (balayage du texte, coûteux). */
    public static final Duration PERIODE_MAX_DETAILS = Duration.ofDays(7);
    /** Période maximale des statistiques et de la liste (rétention des cumuls journaliers). */
    public static final Duration PERIODE_MAX = Duration.ofDays(400);
    /** Nombre maximal de valeurs dans chaque liste de filtres (statuts, chaînes, jobs, etc.). */
    public static final int VALEURS_MAX = 200;
    /** Début des détails d'un run réconcilié après un crash. */
    public static final String PREFIXE_ORPHELIN = "Réconcilié";

    /** Expression SQL de la durée en millisecondes (nulle si le run n'a pas de début ou de fin) ; portable H2 / PostgreSQL. */
    public static final String DUREE_MS = "cast(round((extract(epoch from r.ended_at) - extract(epoch from r.started_at)) * 1000) as bigint)";

    /** Colonnes (ou expressions) SQL portant les dimensions : la tâche statistiques les remplace par celles des cumuls. */
    public record Colonnes(String statut, String type, String application, String environnement, String chaine,
                           String job, String agent, String instance) {
        /** Requête de la liste : table {@code run r}, jointures {@code job j}, {@code chain ch}, {@code application a}, {@code environment e}. */
        public static final Colonnes RUN = new Colonnes("r.status", "j.type", "a.code", "e.code", "ch.id", "r.job_id",
                "r.agent_id", "r.instance_id");
    }

    /**
     * Construit les filtres depuis les paramètres de requête ; {@link IllegalArgumentException} (400) si un paramètre est
     * invalide, si {@code du} >= {@code au}, si la période dépasse 400 jours ou si {@code detailsTexte} est demandé sur plus de 7 jours.
     */
    public static FiltresRuns depuis(Map<String, String> p, Instant maintenant) {
        Instant au = instant(p, "au", maintenant);
        Instant du = instant(p, "du", au.minus(Duration.ofHours(1)));
        if (!du.isBefore(au)) {
            throw new IllegalArgumentException("« du » doit être antérieur à « au »");
        }
        if (Duration.between(du, au).compareTo(PERIODE_MAX) > 0) {
            throw new IllegalArgumentException("La période est limitée à 400 jours");
        }
        String details = texte(p, "detailsTexte");
        if (details != null && Duration.between(du, au).compareTo(PERIODE_MAX_DETAILS) > 0) {
            throw new IllegalArgumentException("« detailsTexte » est limité à une période de 7 jours");
        }
        return new FiltresRuns(du, au,
                liste(p, "statuts", s -> enumeration(RunStatus.class, "statuts", s)),
                liste(p, "types", s -> enumeration(JobType.class, "types", s)),
                liste(p, "applications", Function.identity()),
                liste(p, "environnements", Function.identity()),
                liste(p, "chaines", s -> entier("chaines", s)),
                liste(p, "jobs", s -> entier("jobs", s)),
                liste(p, "agents", s -> entier("agents", s)),
                liste(p, "instances", Function.identity()),
                p.containsKey("codeSortie") && !p.get("codeSortie").isBlank() ? (int) entier("codeSortie", p.get("codeSortie")) : null,
                p.containsKey("tentativesMin") && !p.get("tentativesMin").isBlank() ? (int) entier("tentativesMin", p.get("tentativesMin")) : null,
                optionnel(p, "dureeMin"), optionnel(p, "dureeMax"), optionnel(p, "retardMin"),
                texte(p, "texte"), details,
                "true".equalsIgnoreCase(p.get("forces")), "true".equalsIgnoreCase(p.get("orphelins")));
    }

    /** Ajoute (préfixées par « and ») les conditions des filtres de dimension, sur les colonnes de la requête de liste. */
    public void sql(StringBuilder where, List<Object> params) {
        sql(where, params, Colonnes.RUN);
    }

    public void sql(StringBuilder where, List<Object> params, Colonnes c) {
        dans(where, params, c.statut(), statuts.stream().map(Enum::name).toList());
        dans(where, params, c.type(), types.stream().map(Enum::name).toList());
        dans(where, params, c.application(), applications);
        dans(where, params, c.environnement(), environnements);
        dans(where, params, c.chaine(), chaines);
        dans(where, params, c.job(), jobs);
        dans(where, params, c.agent(), agents);
        dans(where, params, c.instance(), instances);
    }

    /** Ajoute les conditions des filtres de liste seule (jamais appliqués aux statistiques). */
    public void sqlListe(StringBuilder where, List<Object> params) {
        if (codeSortie != null) {
            where.append(" and r.exit_code = ?");
            params.add(codeSortie);
        }
        if (tentativesMin != null) {
            where.append(" and r.attempt >= ?");
            params.add(tentativesMin);
        }
        if (dureeMin != null) {
            where.append(" and ").append(DUREE_MS).append(" >= ?");
            params.add(dureeMin);
        }
        if (dureeMax != null) {
            where.append(" and ").append(DUREE_MS).append(" <= ?");
            params.add(dureeMax);
        }
        if (retardMin != null) {
            where.append(" and r.retard_ms >= ?");
            params.add(retardMin);
        }
        if (texte != null) {
            where.append(" and (lower(j.name) like ? escape '\\' or lower(ch.name) like ? escape '\\')");
            String motif = motif(texte);
            params.add(motif);
            params.add(motif);
        }
        if (detailsTexte != null) {
            where.append(" and lower(r.details) like ? escape '\\'");
            params.add(motif(detailsTexte));
        }
        if (forces) {
            where.append(" and r.forced = true");
        }
        if (orphelins) {
            where.append(" and r.details like ?");
            params.add(PREFIXE_ORPHELIN + "%");
        }
    }

    /** Noms des filtres de liste seule actifs (affichés comme « statistiques calculées sans ces filtres »). */
    public List<String> filtresDeListeActifs() {
        List<String> actifs = new ArrayList<>();
        if (codeSortie != null) actifs.add("codeSortie");
        if (tentativesMin != null) actifs.add("tentativesMin");
        if (dureeMin != null) actifs.add("dureeMin");
        if (dureeMax != null) actifs.add("dureeMax");
        if (retardMin != null) actifs.add("retardMin");
        if (texte != null) actifs.add("texte");
        if (detailsTexte != null) actifs.add("detailsTexte");
        if (forces) actifs.add("forces");
        if (orphelins) actifs.add("orphelins");
        return actifs;
    }

    /**
     * Restreint aux portées lisibles : application de la chaîne ({@code APP:<id>}), environnement ({@code ENV:<code>}) ou
     * ancien regroupement (code), comme {@code AppAuth.Acces#permet(Long, String, String)}. Sans portée : rien.
     */
    public static void restreindre(AppAuth.Acces acces, StringBuilder where, List<Object> params, Colonnes c) {
        if (acces.tout()) {
            return;
        }
        List<Long> chaines = new ArrayList<>();
        List<String> environnements = new ArrayList<>();
        List<String> anciens = new ArrayList<>();
        for (String portee : acces.portees()) {
            if (portee.startsWith("APP:")) {
                try {
                    chaines.add(Long.parseLong(portee.substring(4)));
                } catch (NumberFormatException ignore) {
                    // portée mal formée : ne donne aucun accès
                }
            } else if (portee.startsWith("ENV:")) {
                environnements.add(portee.substring(4));
            } else {
                anciens.add(portee);
            }
        }
        List<String> ou = new ArrayList<>();
        StringBuilder morceau = new StringBuilder();
        List<Object> ps = new ArrayList<>();
        dansOu(ou, ps, c.chaine(), chaines);
        dansOu(ou, ps, c.environnement(), environnements);
        dansOu(ou, ps, c.application(), anciens);
        if (ou.isEmpty()) {
            where.append(" and 1 = 0");
            return;
        }
        morceau.append(" and (").append(String.join(" or ", ou)).append(")");
        where.append(morceau);
        params.addAll(ps);
    }

    private static void dansOu(List<String> ou, List<Object> params, String colonne, List<?> valeurs) {
        if (valeurs.isEmpty()) {
            return;
        }
        ou.add(colonne + " in (" + "?, ".repeat(valeurs.size() - 1) + "?)");
        params.addAll(valeurs);
    }

    private static void dans(StringBuilder where, List<Object> params, String colonne, List<?> valeurs) {
        if (valeurs.isEmpty()) {
            return;
        }
        where.append(" and ").append(colonne).append(" in (").append("?, ".repeat(valeurs.size() - 1)).append("?)");
        params.addAll(valeurs);
    }

    /** Sous-chaîne littérale, insensible à la casse, pour {@code like ... escape '\'}. */
    private static String motif(String s) {
        return "%" + s.toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static String texte(Map<String, String> p, String nom) {
        String v = p.get(nom);
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static Instant instant(Map<String, String> p, String nom, Instant defaut) {
        String v = p.get(nom);
        if (v == null || v.isBlank()) {
            return defaut;
        }
        try {
            return Instant.parse(v.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("« " + nom + " » invalide : instant ISO-8601 attendu");
        }
    }

    private static Long optionnel(Map<String, String> p, String nom) {
        String v = p.get(nom);
        return v == null || v.isBlank() ? null : entier(nom, v);
    }

    private static long entier(String nom, String v) {
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("« " + nom + " » invalide : entier attendu");
        }
    }

    private static <E extends Enum<E>> E enumeration(Class<E> type, String nom, String v) {
        try {
            return Enum.valueOf(type, v);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("« " + nom + " » invalide : valeur inconnue « " + v + " »");
        }
    }

    private static <T> List<T> liste(Map<String, String> p, String nom, Function<String, T> conversion) {
        String v = p.get(nom);
        if (v == null || v.isBlank()) {
            return List.of();
        }
        List<T> res = new ArrayList<>();
        for (String morceau : v.split(",")) {
            if (!morceau.isBlank()) {
                if (res.size() >= VALEURS_MAX) {
                    throw new IllegalArgumentException("« " + nom + " » : au plus " + VALEURS_MAX + " valeurs");
                }
                res.add(conversion.apply(morceau.trim()));
            }
        }
        return List.copyOf(res);
    }
}
