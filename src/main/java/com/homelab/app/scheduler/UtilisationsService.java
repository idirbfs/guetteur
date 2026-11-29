package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;

/**
 * « Utilisé par » (#282) des ressources, connexions, calendriers et agents : qui s'en sert, par environnement, application
 * et job. Calculé à la lecture, sans table : une requête groupée par type de lien (pas de N+1). Ne compte que les jobs
 * actifs de la version publiée (étape non retirée) ; les brouillons n'existent pas dans ces tables.
 *
 * <p>Origine des liens : ressource par {@code job_ressource} ; agent par {@code job.agent_id} ; calendrier par
 * {@code job_trigger.calendar_id}, {@code echeance_application.calendar_id} et les calendriers dérivés
 * ({@code base_calendar_id}, transitif) ; connexion par le champ {@code connexion} du {@code task_payload} des jobs.
 * Un lien porté par l'application seule (déclencheur de chaîne, échéance) est une application sans job : il compte dans
 * {@code applications} mais pas dans {@code jobs}.
 *
 * <p>Seules les applications que l'appelant peut lire sont comptées (prédicat {@code lisible(chaîne, code d'environnement)}).
 */
@Service
public class UtilisationsService {

    public enum Type { RESSOURCE, CONNEXION, CALENDRIER, AGENT }

    public record EnvResume(Long id, String code, int applications, int jobs) {
    }

    /** Résumé « utilisePar » d'un objet : les environnements qui l'utilisent. */
    public record Resume(List<EnvResume> environnements) {
        public static final Resume VIDE = new Resume(List.of());
    }

    public record ArbreJob(Long id, String nom, String detail) {
    }

    /** {@code detail} : lien porté par l'application elle-même (déclencheur de chaîne, échéance) ; nul sinon. */
    public record ArbreApp(Long id, String nom, String detail, List<ArbreJob> jobs) {
    }

    public record ArbreEnv(Long environnementId, String environnement, List<ArbreApp> applications) {
    }

    /** Un lien : l'objet est utilisé par ce job (ou par cette application seule si {@code job} est nul). */
    private record Lien(long env, String code, long chaine, String nomChaine, Long job, String nomJob, String detail) {
        Lien avecDetail(String d) {
            return new Lien(env, code, chaine, nomChaine, job, nomJob, d);
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ACTIFS = " join chain_step s on s.job_id = j.id and s.retired = false"
            + " join chain c on c.id = s.chain_id join environment e on e.id = c.environment_id ";
    private static final String COLONNES_CHAINE = "e.id, e.code, c.id, c.name";
    /** Types de job dont le payload JSON désigne une connexion par son nom. */
    private static final String TYPES_A_CONNEXION = "('SQL_SCRIPT','SSH','SFTP','FILE_WATCH','EMAIL','MESSAGE')";

    private final JdbcTemplate jdbc;

    public UtilisationsService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Résumés de tous les objets du type, indexés par identifiant (un objet sans utilisateur n'a pas d'entrée). */
    @Transactional(readOnly = true)
    public Map<Long, Resume> resumes(Type type, BiPredicate<Long, String> lisible) {
        Map<Long, Resume> resultat = new HashMap<>();
        liens(type).forEach((id, liens) -> {
            Resume r = resume(liens, lisible);
            if (!r.environnements().isEmpty()) {
                resultat.put(id, r);
            }
        });
        return resultat;
    }

    @Transactional(readOnly = true)
    public Resume resume(Type type, long id, BiPredicate<Long, String> lisible) {
        return resume(liens(type).getOrDefault(id, List.of()), lisible);
    }

    /** Arbre détaillé : environnement, applications, jobs, avec le détail de chaque lien. */
    @Transactional(readOnly = true)
    public List<ArbreEnv> arbre(Type type, long id, BiPredicate<Long, String> lisible) {
        Map<String, ArbreEnvEnCours> parEnv = new TreeMap<>();
        for (Lien l : liens(type).getOrDefault(id, List.of())) {
            if (!lisible.test(l.chaine(), l.code())) {
                continue;
            }
            ArbreEnvEnCours env = parEnv.computeIfAbsent(l.code(), k -> new ArbreEnvEnCours(l.env(), l.code()));
            ArbreAppEnCours app = env.apps.computeIfAbsent(l.nomChaine() + "\u0000" + l.chaine(),
                    k -> new ArbreAppEnCours(l.chaine(), l.nomChaine()));
            if (l.job() == null) {
                ajouter(app.details, l.detail());
            } else {
                ajouter(app.jobs.computeIfAbsent(l.job(), k -> new ArbreJobEnCours(l.job(), l.nomJob())).details, l.detail());
            }
        }
        List<ArbreEnv> arbre = new ArrayList<>();
        for (ArbreEnvEnCours env : parEnv.values()) {
            List<ArbreApp> apps = new ArrayList<>();
            for (ArbreAppEnCours app : env.apps.values()) {
                List<ArbreJob> jobs = app.jobs.values().stream()
                        .sorted(Comparator.comparing((ArbreJobEnCours j) -> j.nom, String.CASE_INSENSITIVE_ORDER))
                        .map(j -> new ArbreJob(j.id, j.nom, joindre(j.details))).toList();
                apps.add(new ArbreApp(app.id, app.nom, joindre(app.details), jobs));
            }
            arbre.add(new ArbreEnv(env.id, env.code, apps));
        }
        return arbre;
    }

    // ---- accumulateurs de l'arbre ----

    private static final class ArbreEnvEnCours {
        final long id;
        final String code;
        final Map<String, ArbreAppEnCours> apps = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        ArbreEnvEnCours(long id, String code) {
            this.id = id;
            this.code = code;
        }
    }

    private static final class ArbreAppEnCours {
        final long id;
        final String nom;
        final Set<String> details = new LinkedHashSet<>();
        final Map<Long, ArbreJobEnCours> jobs = new LinkedHashMap<>();

        ArbreAppEnCours(long id, String nom) {
            this.id = id;
            this.nom = nom;
        }
    }

    private static final class ArbreJobEnCours {
        final long id;
        final String nom;
        final Set<String> details = new LinkedHashSet<>();

        ArbreJobEnCours(long id, String nom) {
            this.id = id;
            this.nom = nom;
        }
    }

    private static void ajouter(Set<String> details, String detail) {
        if (detail != null && !detail.isBlank()) {
            details.add(detail);
        }
    }

    private static String joindre(Set<String> details) {
        return details.isEmpty() ? null : String.join(" ; ", details);
    }

    // ---- résumé ----

    private static Resume resume(List<Lien> liens, BiPredicate<Long, String> lisible) {
        Map<String, Set<Long>> apps = new TreeMap<>();
        Map<String, Set<Long>> jobs = new HashMap<>();
        Map<String, Long> ids = new HashMap<>();
        for (Lien l : liens) {
            if (!lisible.test(l.chaine(), l.code())) {
                continue;
            }
            ids.put(l.code(), l.env());
            apps.computeIfAbsent(l.code(), k -> new LinkedHashSet<>()).add(l.chaine());
            if (l.job() != null) {
                jobs.computeIfAbsent(l.code(), k -> new LinkedHashSet<>()).add(l.job());
            }
        }
        List<EnvResume> envs = new ArrayList<>();
        apps.forEach((code, a) -> envs.add(new EnvResume(ids.get(code), code, a.size(), jobs.getOrDefault(code, Set.of()).size())));
        return new Resume(envs);
    }

    /**
     * Codes des environnements qui utilisent chacun des objets désignés (recherche : requêtes restreintes à ces objets, pour
     * rester rapide à chaque frappe). Seules les applications lisibles sont comptées.
     */
    @Transactional(readOnly = true)
    public Map<Long, List<String>> codesEnvironnements(Type type, java.util.Collection<Long> ids, BiPredicate<Long, String> lisible) {
        Map<Long, List<String>> codes = new HashMap<>();
        if (ids.isEmpty()) {
            return codes;
        }
        Set<Long> voulus = new LinkedHashSet<>(ids);
        liens(type, voulus).forEach((id, liens) -> {
            if (voulus.contains(id)) {
                codes.put(id, liens.stream().filter(l -> lisible.test(l.chaine(), l.code())).map(Lien::code).distinct().sorted().toList());
            }
        });
        return codes;
    }

    // ---- liens ----

    private Map<Long, List<Lien>> liens(Type type) {
        return liens(type, null);
    }

    /** {@code ids} nul : tous les objets ; sinon, restreint à ces objets (les calendriers, peu nombreux, sont toujours lus en entier). */
    private Map<Long, List<Lien>> liens(Type type, Set<Long> ids) {
        return switch (type) {
            case RESSOURCE -> liensRessources(ids);
            case AGENT -> liensAgents(ids);
            case CALENDRIER -> liensCalendriers();
            case CONNEXION -> liensConnexions(ids);
        };
    }

    /** « and colonne in (1, 2, 3) » : identifiants numériques seuls, aucune valeur de l'appelant dans la requête. */
    private static String dans(String colonne, Set<Long> ids) {
        return ids == null ? "" : " and " + colonne + " in (" + ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(",")) + ")";
    }

    private Map<Long, List<Lien>> liensRessources(Set<Long> ids) {
        Map<Long, List<Lien>> liens = new HashMap<>();
        jdbc.query("select jr.ressource_id, " + COLONNES_CHAINE + ", j.id, j.name, jr.quantite from job_ressource jr "
                + "join job j on j.id = jr.job_id" + ACTIFS + "where 1 = 1" + dans("jr.ressource_id", ids), rs -> {
            liens.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new Lien(rs.getLong(2), rs.getString(3),
                    rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getString(7), "quantité " + rs.getInt(8)));
        });
        return liens;
    }

    private Map<Long, List<Lien>> liensAgents(Set<Long> ids) {
        Map<Long, List<Lien>> liens = new HashMap<>();
        jdbc.query("select j.agent_id, " + COLONNES_CHAINE + ", j.id, j.name, j.type from job j" + ACTIFS
                + "where j.agent_id is not null" + dans("j.agent_id", ids), rs -> {
            liens.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new Lien(rs.getLong(2), rs.getString(3),
                    rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getString(7), "job " + rs.getString(8)));
        });
        return liens;
    }

    private Map<Long, List<Lien>> liensConnexions(Set<Long> ids) {
        Map<String, Long> idParNom = new HashMap<>();
        jdbc.query("select id, name from connexion where 1 = 1" + dans("id", ids), rs -> {
            idParNom.put(rs.getString(2), rs.getLong(1));
        });
        Map<Long, List<Lien>> liens = new HashMap<>();
        jdbc.query("select j.task_payload, " + COLONNES_CHAINE + ", j.id, j.name, j.type from job j" + ACTIFS
                + "where j.type in " + TYPES_A_CONNEXION + " and j.task_payload is not null", rs -> {
            String payload = rs.getString(1);
            if (!payload.contains("\"connexion\"")) {
                return; // pas de JSON à lire pour la plupart des payloads
            }
            try {
                JsonNode n = MAPPER.readTree(payload).path("connexion");
                Long id = n.isTextual() ? idParNom.get(n.asText()) : null;
                if (id != null) {
                    liens.computeIfAbsent(id, k -> new ArrayList<>()).add(new Lien(rs.getLong(2), rs.getString(3),
                            rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getString(7), "job " + rs.getString(8)));
                }
            } catch (Exception e) {
                // payload illisible : ne désigne aucune connexion
            }
        });
        return liens;
    }

    private Map<Long, List<Lien>> liensCalendriers() {
        Map<Long, List<Lien>> directs = new HashMap<>();
        // déclencheurs d'application
        jdbc.query("select t.calendar_id, " + COLONNES_CHAINE + ", t.schedule_type, t.cron_expression, t.cycle_seconds, "
                + "t.enabled from job_trigger t join chain c on c.id = t.target_id join environment e on e.id = c.environment_id "
                + "where t.target_type = 'CHAIN' and t.calendar_id is not null", rs -> {
            directs.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new Lien(rs.getLong(2), rs.getString(3),
                    rs.getLong(4), rs.getString(5), null, null,
                    detailDeclencheur(rs.getString(6), rs.getString(7), (Integer) rs.getObject(8), rs.getBoolean(9))));
        });
        // déclencheurs de job
        jdbc.query("select t.calendar_id, " + COLONNES_CHAINE + ", j.id, j.name, t.schedule_type, t.cron_expression, "
                + "t.cycle_seconds, t.enabled from job_trigger t join job j on j.id = t.target_id" + ACTIFS
                + "where t.target_type = 'JOB' and t.calendar_id is not null", rs -> {
            directs.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new Lien(rs.getLong(2), rs.getString(3),
                    rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getString(7),
                    detailDeclencheur(rs.getString(8), rs.getString(9), (Integer) rs.getObject(10), rs.getBoolean(11))));
        });
        // échéances d'application
        jdbc.query("select ea.calendar_id, " + COLONNES_CHAINE + ", ea.libelle from echeance_application ea "
                + "join chain c on c.id = ea.chain_id join environment e on e.id = c.environment_id "
                + "where ea.calendar_id is not null", rs -> {
            directs.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(new Lien(rs.getLong(2), rs.getString(3),
                    rs.getLong(4), rs.getString(5), null, null, "échéance « " + rs.getString(6) + " »"));
        });
        // calendriers dérivés : base -> dérivés (transitif)
        Map<Long, List<Long>> derives = new HashMap<>();
        Map<Long, String> noms = new HashMap<>();
        jdbc.query("select id, name, base_calendar_id from calendar", rs -> {
            noms.put(rs.getLong(1), rs.getString(2));
            long base = rs.getLong(3);
            if (!rs.wasNull()) {
                derives.computeIfAbsent(base, k -> new ArrayList<>()).add(rs.getLong(1));
            }
        });
        Map<Long, List<Lien>> liens = new HashMap<>();
        for (Long id : noms.keySet()) {
            List<Lien> l = new ArrayList<>(directs.getOrDefault(id, List.of()));
            Set<Long> vus = new LinkedHashSet<>(Set.of(id));
            List<Long> pile = new ArrayList<>(derives.getOrDefault(id, List.of()));
            while (!pile.isEmpty()) {
                Long d = pile.remove(pile.size() - 1);
                if (!vus.add(d)) {
                    continue; // cycle de bases : jamais en boucle
                }
                for (Lien lien : directs.getOrDefault(d, List.of())) {
                    l.add(lien.avecDetail("via le calendrier dérivé " + noms.get(d)
                            + (lien.detail() == null ? "" : " (" + lien.detail() + ")")));
                }
                pile.addAll(derives.getOrDefault(d, List.of()));
            }
            if (!l.isEmpty()) {
                liens.put(id, l);
            }
        }
        return liens;
    }

    /** « déclencheur CRON 03:00 », « déclencheur CYCLIC toutes les 300 s », « déclencheur MANUAL » (+ « désactivé »). */
    static String detailDeclencheur(String type, String cron, Integer cycleSecondes, boolean actif) {
        String quand = switch (type == null ? "" : type) {
            case "CRON" -> " " + heureDeCron(cron);
            case "CYCLIC" -> cycleSecondes == null ? "" : " toutes les " + cycleSecondes + " s";
            default -> "";
        };
        return "déclencheur " + type + quand + (actif ? "" : " (désactivé)");
    }

    /** {@code s m h * * *} (ou 5 champs) devient {@code HH:mm} ; toute autre expression est rendue telle quelle. */
    public static String heureDeCron(String cron) {
        if (cron == null) {
            return "";
        }
        String[] p = cron.trim().split("\\s+");
        int decalage = p.length == 6 ? 1 : 0;
        if ((p.length == 6 || p.length == 5) && p[decalage + 2].equals("*") && p[decalage + 3].equals("*")
                && p[decalage + 4].equals("*") && p[decalage].matches("\\d{1,2}") && p[decalage + 1].matches("\\d{1,2}")) {
            return String.format("%02d:%02d", Integer.parseInt(p[decalage + 1]), Integer.parseInt(p[decalage]));
        }
        return cron.trim();
    }
}
