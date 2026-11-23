package com.homelab.app.runs;

import com.homelab.app.runs.FiltresRuns.Colonnes;
import com.homelab.app.runs.StatistiquesVue.EnCours;
import com.homelab.app.runs.StatistiquesVue.Histogramme;
import com.homelab.app.runs.StatistiquesVue.Indicateurs;
import com.homelab.app.runs.StatistiquesVue.LigneClassement;
import com.homelab.app.runs.StatistiquesVue.ParAgent;
import com.homelab.app.runs.StatistiquesVue.ParInstance;
import com.homelab.app.runs.StatistiquesVue.Part;
import com.homelab.app.runs.StatistiquesVue.Point;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.web.AppAuth;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Statistiques de la page Runs (spec §4.2) : un seul calcul pour toute la page, lu dans les cumuls
 * ({@code run_stat_minute / heure / jour}, tâche cumul) sauf les runs en cours, lus directement dans {@code run}.
 *
 * <p>Table choisie selon la durée de la période : minute (≤ 6 h), heure (≤ 14 jours), jour au-delà, et au moins heure si {@code du}
 * a plus de 48 h, jour s’il a plus de 14 jours (tables fines purgées) ; la table minute n’a
 * ni job, ni agent, ni instance : un filtre sur l'une de ces dimensions, ou les répartitions et classements qui les
 * portent, passent par la table heure (heures couvertes par la période). Les bornes de période sont alignées sur la
 * tranche (le jour commence à minuit dans {@code scheduler.timezone}). Les centiles sont approchés depuis les
 * histogrammes (interpolation dans la tranche). Les filtres de liste seule sont ignorés ({@code filtresIgnores}).
 *
 * <p>Toute valeur utilisateur passe par un paramètre de requête ({@code ?}).
 */
@Component
public class StatistiquesRuns {

    static final Duration PERIODE_MAX_MINUTE = Duration.ofHours(6);
    static final Duration PERIODE_MAX_HEURE = Duration.ofDays(14);
    /** Rétention de la table minute (voir {@code CumulRuns#purger}). */
    static final Duration RETENTION_MINUTE = Duration.ofHours(48);
    private static final int TAILLE_CLASSEMENT = 10;

    /** Pas des séries, avec la table de cumul correspondante. */
    enum Pas {
        MINUTE("run_stat_minute"), HEURE("run_stat_heure"), JOUR("run_stat_jour");

        final String table;

        Pas(String table) {
            this.table = table;
        }

        Instant aligner(Instant t, ZoneId zone) {
            return switch (this) {
                case MINUTE -> t.truncatedTo(ChronoUnit.MINUTES);
                case HEURE -> t.truncatedTo(ChronoUnit.HOURS);
                case JOUR -> t.atZone(zone).toLocalDate().atStartOfDay(zone).toInstant();
            };
        }

        /** Début de la tranche suivante (un jour dure 23 ou 25 h lors des changements d'heure). */
        Instant suivant(Instant tranche, ZoneId zone) {
            return switch (this) {
                case MINUTE -> tranche.plus(1, ChronoUnit.MINUTES);
                case HEURE -> tranche.plus(1, ChronoUnit.HOURS);
                case JOUR -> tranche.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant();
            };
        }
    }

    /** Cumul des mesures de plusieurs lignes : nombre, relances, durées, retards et histogrammes. */
    private static final class Mesures {
        long nb, relances, sommeDuree, maxDuree, nbRetard, sommeRetard, maxRetard;
        final long[] d = new long[Tranches.NB];
        final long[] r = new long[Tranches.NB];

        void ajouter(ResultSet rs, int c) throws SQLException {
            nb += rs.getLong(c);
            relances += rs.getLong(c + 1);
            sommeDuree += rs.getLong(c + 2);
            maxDuree = Math.max(maxDuree, rs.getLong(c + 3));
            nbRetard += rs.getLong(c + 4);
            sommeRetard += rs.getLong(c + 5);
            maxRetard = Math.max(maxRetard, rs.getLong(c + 6));
            for (int i = 0; i < Tranches.NB; i++) {
                d[i] += rs.getLong(c + 7 + i);
                r[i] += rs.getLong(c + 7 + Tranches.NB + i);
            }
        }

        void ajouter(Mesures autre) {
            nb += autre.nb;
            relances += autre.relances;
            sommeDuree += autre.sommeDuree;
            maxDuree = Math.max(maxDuree, autre.maxDuree);
            nbRetard += autre.nbRetard;
            sommeRetard += autre.sommeRetard;
            maxRetard = Math.max(maxRetard, autre.maxRetard);
            for (int i = 0; i < Tranches.NB; i++) {
                d[i] += autre.d[i];
                r[i] += autre.r[i];
            }
        }
    }

    /** Une tranche de la série : nombres par statut final et histogrammes. */
    private static final class Tranche {
        long ok, ko, sautes, arretes;
        final Mesures mesures = new Mesures();
    }

    /** Clause {@code from}/{@code where} et paramètres d'une requête sur une table de cumul. */
    private record Requete(String sql, List<Object> params) {
    }

    /** Sommes à lire sur une table de cumul : mesures, puis histogrammes de durée et de retard. */
    private static final String SOMMES;

    static {
        StringBuilder sb = new StringBuilder("sum(s.nb), sum(s.nb_relances), sum(s.somme_duree_ms), max(s.max_duree_ms),"
                + " sum(s.nb_retard), sum(s.somme_retard_ms), max(s.max_retard_ms)");
        for (char p : new char[]{'d', 'r'}) {
            for (int i = 0; i < Tranches.NB; i++) {
                sb.append(", sum(s.").append(Tranches.colonne(p, i)).append(')');
            }
        }
        SOMMES = sb.toString();
    }

    private static final String JOINTURES = " join chain ch on ch.id = s.chain_id"
            + " join environment e on e.id = ch.environment_id";

    private static final Colonnes CUMUL = new Colonnes("s.statut", "s.job_type", "e.code", "s.chain_id",
            "s.job_id", "s.agent_id", "s.instance_id");

    private final JdbcTemplate jdbc;
    private final ClockService horloge;

    private final AtomicLong calculs = new AtomicLong();
    private final long cacheMs;
    private final ConcurrentHashMap<CleCache, Entree> cache = new ConcurrentHashMap<>();

    /** Clé du cache : filtres (instants à la seconde) et portées de l'utilisateur. */
    private record CleCache(FiltresRuns filtres, boolean tout, Set<String> portees) {
    }

    /** Résultat (ou calcul en cours) d'une clé, valable jusqu'à {@code expireNs} ({@code System.nanoTime}). */
    private record Entree(CompletableFuture<StatistiquesVue> resultat, long expireNs) {
    }

    private final com.homelab.app.execution.lecture.LecteurExecutions lecteur;

    public StatistiquesRuns(JdbcTemplate jdbc, ClockService horloge, SchedulerProperties properties,
                            com.homelab.app.execution.lecture.LecteurExecutions lecteur) {
        this.lecteur = lecteur;
        this.jdbc = jdbc;
        this.horloge = horloge;
        this.cacheMs = properties.getRuns().getStatsCacheMs();
    }

    /** Nombre de calculs réellement exécutés (hors réponses servies par le cache) : visible pour les tests. */
    long nbCalculs() {
        return calculs.get();
    }

    /**
     * Calcule les statistiques, avec un cache de {@code scheduler.runs.stats-cache-ms} (2 s ; 0 = désactivé) par
     * (filtres, portées) et « single-flight » : un seul calcul concurrent par clé, les autres appels attendent son résultat.
     */
    public StatistiquesVue calculer(FiltresRuns f, AppAuth.Acces acces) {
        if (cacheMs <= 0) {
            return calculerSansCache(f, acces);
        }
        FiltresRuns normalise = new FiltresRuns(f.du().truncatedTo(ChronoUnit.SECONDS), f.au().truncatedTo(ChronoUnit.SECONDS),
                f.statuts(), f.types(), f.environnements(), f.chaines(), f.jobs(), f.agents(),
                f.instances(), f.codeSortie(), f.tentativesMin(), f.dureeMin(), f.dureeMax(), f.retardMin(), f.texte(),
                f.detailsTexte(), f.forces(), f.orphelins());
        CleCache cle = new CleCache(normalise, acces.tout(), Set.copyOf(acces.portees()));
        long maintenant = System.nanoTime();
        cache.values().removeIf(e -> e.resultat().isDone() && maintenant - e.expireNs() > 0);
        boolean[] proprietaire = {false};
        Entree entree = cache.compute(cle, (k, ancienne) -> {
            if (ancienne != null && (!ancienne.resultat().isDone() || maintenant - ancienne.expireNs() <= 0)
                    && !(ancienne.resultat().isDone() && ancienne.resultat().isCompletedExceptionally())) {
                return ancienne;
            }
            proprietaire[0] = true;
            return new Entree(new CompletableFuture<>(), maintenant + cacheMs * 1_000_000L);
        });
        if (!proprietaire[0]) {
            return entree.resultat().join();
        }
        try {
            StatistiquesVue vue = calculerSansCache(f, acces);
            entree.resultat().complete(vue);
            return vue;
        } catch (RuntimeException | Error e) {
            cache.remove(cle, entree);
            entree.resultat().completeExceptionally(e);
            throw e;
        }
    }

    private StatistiquesVue calculerSansCache(FiltresRuns f, AppAuth.Acces acces) {
        calculs.incrementAndGet();
        ZoneId zone = horloge.zone();
        Duration periode = Duration.between(f.du(), f.au());
        Pas pas = periode.compareTo(PERIODE_MAX_MINUTE) <= 0 ? Pas.MINUTE
                : periode.compareTo(PERIODE_MAX_HEURE) <= 0 ? Pas.HEURE : Pas.JOUR;
        // les tables fines sont purgées (minute 48 h, heure 14 jours) : une période ANCIENNE passe aussi par la table plus grossière
        Duration age = Duration.between(f.du(), horloge.now());
        Pas pasAge = age.compareTo(PERIODE_MAX_HEURE) > 0 ? Pas.JOUR : age.compareTo(RETENTION_MINUTE) > 0 ? Pas.HEURE : Pas.MINUTE;
        if (pasAge.ordinal() > pas.ordinal()) {
            pas = pasAge;
        }
        boolean parDetail = !f.jobs().isEmpty() || !f.agents().isEmpty() || !f.instances().isEmpty();
        if (pas == Pas.MINUTE && parDetail) {
            pas = Pas.HEURE; // la table minute n'a ni job, ni agent, ni instance : on ne peut pas ignorer le filtre
        }
        Pas pasDetail = pas == Pas.MINUTE ? Pas.HEURE : pas;

        Requete principale = requete(pas, f, acces, "");
        Map<Instant, Tranche> tranches = new TreeMap<>();
        Mesures global = new Mesures();
        Map<String, Long> parStatut = new HashMap<>();
        jdbc.query("select s.tranche, s.statut, " + SOMMES + principale.sql() + " group by s.tranche, s.statut", rs -> {
            Tranche t = tranches.computeIfAbsent(rs.getTimestamp(1).toInstant(), k -> new Tranche());
            String statut = rs.getString(2);
            long nb = rs.getLong(3);
            switch (statut) {
                case "DONE_OK" -> t.ok += nb;
                case "DONE_KO" -> t.ko += nb;
                case "SKIPPED" -> t.sautes += nb;
                case "ABORTED" -> t.arretes += nb;
                default -> { }
            }
            parStatut.merge(statut, nb, Long::sum);
            t.mesures.ajouter(rs, 3);
            global.ajouter(rs, 3);
        }, principale.params().toArray());

        Map<String, Long> parType = new HashMap<>();
        Map<String, Long> parEnvironnement = new HashMap<>();
        jdbc.query("select s.job_type, e.code, sum(s.nb)" + principale.sql() + " group by s.job_type, e.code",
                rs -> {
                    parType.merge(rs.getString(1), rs.getLong(3), Long::sum);
                    parEnvironnement.merge(rs.getString(2), rs.getLong(3), Long::sum);
                }, principale.params().toArray());

        Requete enEchec = requete(pas, f, acces, " and s.statut = 'DONE_KO'");
        List<LigneClassement> chainesEchecs = jdbc.query("select s.chain_id, ch.name, sum(s.nb) as n" + enEchec.sql()
                        + " group by s.chain_id, ch.name order by n desc, s.chain_id limit " + TAILLE_CLASSEMENT,
                (rs, i) -> new LigneClassement(rs.getLong(1), rs.getString(2), null, rs.getLong(3), rs.getLong(3)),
                enEchec.params().toArray());

        Requete detail = pasDetail == pas ? principale : requete(pasDetail, f, acces, "");
        List<Part> parAgent = jdbc.query("select s.agent_id, ag.nom, sum(s.nb) as n" + detail.sql().replace(JOINTURES,
                        JOINTURES + " left join agent ag on ag.id = s.agent_id") + " and s.agent_id <> 0"
                        + " group by s.agent_id, ag.nom order by n desc, s.agent_id",
                (rs, i) -> new Part(String.valueOf(rs.getLong(1)), rs.getString(2) == null ? "agent " + rs.getLong(1) : rs.getString(2),
                        rs.getLong(3)), detail.params().toArray());
        List<Part> parInstance = jdbc.query("select s.instance_id, sum(s.nb) as n" + detail.sql() + " and s.instance_id <> ''"
                        + " group by s.instance_id order by n desc, s.instance_id",
                (rs, i) -> new Part(rs.getString(1), rs.getString(1), rs.getLong(2)), detail.params().toArray());
        List<Object[]> jobs = jdbc.query("select s.job_id, j.name, s.chain_id, ch.name, sum(case when s.statut = 'DONE_KO' then s.nb"
                        + " else 0 end), " + SOMMES + detail.sql().replace(JOINTURES, JOINTURES + " join job j on j.id = s.job_id")
                        + " group by s.job_id, j.name, s.chain_id, ch.name",
                (rs, i) -> {
                    Mesures m = new Mesures();
                    m.ajouter(rs, 6);
                    return new Object[]{rs.getLong(1), rs.getString(2), rs.getString(4), rs.getLong(5), m};
                }, detail.params().toArray());

        Map<Instant, Long> demarres = demarres(pas, f, acces, zone, tranches);

        return new StatistiquesVue(indicateurs(global, parStatut, periode), enCours(f, acces), pas.name(),
                serie(pas, f, zone, tranches, demarres),
                repartitions(parStatut, parType, parEnvironnement, parAgent, parInstance),
                classements(jobs, chainesEchecs),
                new Histogramme(bornes(Tranches.BORNES_DUREE_MS), liste(global.d)),
                new Histogramme(bornes(Tranches.BORNES_RETARD_MS), liste(global.r)), f.filtresDeListeActifs());
    }

    // ---- requêtes sur les cumuls --------------------------------------------------------------------------------

    /** {@code from ... where ...} d'une table de cumul : période alignée, dimensions, droits ; {@code extra} en plus. */
    private Requete requete(Pas pas, FiltresRuns f, AppAuth.Acces acces, String extra) {
        ZoneId zone = horloge.zone();
        Instant debut = pas.aligner(f.du(), zone);
        Instant fin = pas.suivant(pas.aligner(f.au().minusMillis(1), zone), zone);
        StringBuilder where = new StringBuilder(" where s.tranche >= ? and s.tranche < ? and s.statut <> 'DEMARRE'")
                .append(extra);
        List<Object> params = new ArrayList<>(List.of(Timestamp.from(debut), Timestamp.from(fin)));
        f.sql(where, params, CUMUL);
        FiltresRuns.restreindre(acces, where, params, CUMUL);
        return new Requete(" from " + pas.table + " s" + JOINTURES + where, params);
    }

    /**
     * Démarrages par tranche de la série : seule la table minute les porte (statut pseudo {@code DEMARRE}, conservée
     * 48 h) et sans job, agent ni instance ; ces filtres, et le statut, ne s'y appliquent donc pas.
     */
    private Map<Instant, Long> demarres(Pas pas, FiltresRuns f, AppAuth.Acces acces, ZoneId zone, Map<Instant, Tranche> tranches) {
        Instant debut = pas.aligner(f.du(), zone);
        Instant fin = pas.suivant(pas.aligner(f.au().minusMillis(1), zone), zone);
        FiltresRuns allege = new FiltresRuns(f.du(), f.au(), List.of(), f.types(), f.environnements(),
                f.chaines(), List.of(), List.of(), List.of(), null, null, null, null, null, null, null, false, false);
        StringBuilder where = new StringBuilder(" where s.tranche >= ? and s.tranche < ? and s.statut = 'DEMARRE'");
        List<Object> params = new ArrayList<>(List.of(Timestamp.from(debut), Timestamp.from(fin)));
        allege.sql(where, params, CUMUL);
        FiltresRuns.restreindre(acces, where, params, CUMUL);
        Map<Instant, Long> res = new HashMap<>();
        jdbc.query("select s.tranche, sum(s.nb) from run_stat_minute s" + JOINTURES + where + " group by s.tranche",
                rs -> {
                    res.merge(pas.aligner(rs.getTimestamp(1).toInstant(), zone), rs.getLong(2), Long::sum);
                }, params.toArray());
        return res;
    }

    // ---- assemblage ----------------------------------------------------------------------------------------------

    private static Indicateurs indicateurs(Mesures g, Map<String, Long> parStatut, Duration periode) {
        long ok = parStatut.getOrDefault("DONE_OK", 0L);
        long ko = parStatut.getOrDefault("DONE_KO", 0L);
        long nbDuree = somme(g.d);
        long nbRetard = g.nbRetard;
        double minutes = Math.max(1, periode.toSeconds()) / 60.0;
        return new Indicateurs(g.nb, ok, ko, parStatut.getOrDefault("SKIPPED", 0L), parStatut.getOrDefault("ABORTED", 0L),
                ok + ko == 0 ? null : (double) ok / (ok + ko), g.relances,
                nbDuree == 0 ? null : Math.round((double) g.sommeDuree / nbDuree),
                arrondi(Centiles.centile(g.d, Tranches.BORNES_DUREE_MS, 0.50)),
                arrondi(Centiles.centile(g.d, Tranches.BORNES_DUREE_MS, 0.95)),
                arrondi(Centiles.centile(g.d, Tranches.BORNES_DUREE_MS, 0.99)),
                nbDuree == 0 ? null : g.maxDuree,
                nbRetard == 0 ? null : Math.round((double) g.sommeRetard / nbRetard),
                arrondi(Centiles.centile(g.r, Tranches.BORNES_RETARD_MS, 0.50)),
                arrondi(Centiles.centile(g.r, Tranches.BORNES_RETARD_MS, 0.95)),
                arrondi(Centiles.centile(g.r, Tranches.BORNES_RETARD_MS, 0.99)),
                nbRetard == 0 ? null : g.maxRetard, g.nb / minutes);
    }

    /** Série sans trou : de la première à la dernière tranche de la période, tranches vides à 0 (centiles nuls). */
    private List<Point> serie(Pas pas, FiltresRuns f, ZoneId zone, Map<Instant, Tranche> tranches, Map<Instant, Long> demarres) {
        List<Point> serie = new ArrayList<>();
        Instant fin = pas.suivant(pas.aligner(f.au().minusMillis(1), zone), zone);
        for (Instant t = pas.aligner(f.du(), zone); t.isBefore(fin); t = pas.suivant(t, zone)) {
            Tranche tr = tranches.get(t);
            long dem = demarres.getOrDefault(t, 0L);
            if (tr == null) {
                serie.add(new Point(t, 0, 0, 0, 0, dem, null, null, null, null));
            } else {
                serie.add(new Point(t, tr.ok, tr.ko, tr.sautes, tr.arretes, dem,
                        arrondi(Centiles.centile(tr.mesures.d, Tranches.BORNES_DUREE_MS, 0.50)),
                        arrondi(Centiles.centile(tr.mesures.d, Tranches.BORNES_DUREE_MS, 0.95)),
                        arrondi(Centiles.centile(tr.mesures.r, Tranches.BORNES_RETARD_MS, 0.50)),
                        arrondi(Centiles.centile(tr.mesures.r, Tranches.BORNES_RETARD_MS, 0.95))));
            }
        }
        return serie;
    }

    private static Map<String, List<Part>> repartitions(Map<String, Long> statut, Map<String, Long> type,
                                                        Map<String, Long> environnement,
                                                        List<Part> agent, List<Part> instance) {
        Map<String, List<Part>> res = new LinkedHashMap<>();
        res.put("statut", parts(statut));
        res.put("type", parts(type));
        res.put("environnement", parts(environnement));
        res.put("agent", agent);
        res.put("instance", instance);
        return res;
    }

    private static List<Part> parts(Map<String, Long> valeurs) {
        return valeurs.entrySet().stream().filter(e -> e.getValue() > 0)
                .sorted(Map.Entry.<String, Long>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .map(e -> new Part(e.getKey(), e.getKey(), e.getValue())).toList();
    }

    /** Classements (10 lignes au plus) ; un job d'une chaîne est une ligne (id du job, nom de la chaîne). */
    private static Map<String, List<LigneClassement>> classements(List<Object[]> jobs, List<LigneClassement> chainesEchecs) {
        List<LigneClassement> longs = new ArrayList<>();
        List<LigneClassement> retards = new ArrayList<>();
        List<LigneClassement> echecs = new ArrayList<>();
        List<LigneClassement> frequents = new ArrayList<>();
        for (Object[] o : jobs) {
            long id = (Long) o[0];
            String nom = (String) o[1];
            String chaine = (String) o[2];
            long ko = (Long) o[3];
            Mesures m = (Mesures) o[4];
            Double p95Duree = Centiles.centile(m.d, Tranches.BORNES_DUREE_MS, 0.95);
            Double p95Retard = Centiles.centile(m.r, Tranches.BORNES_RETARD_MS, 0.95);
            if (p95Duree != null) {
                longs.add(new LigneClassement(id, nom, chaine, Math.round(p95Duree), m.nb));
            }
            if (p95Retard != null) {
                retards.add(new LigneClassement(id, nom, chaine, Math.round(p95Retard), m.nb));
            }
            if (ko > 0) {
                echecs.add(new LigneClassement(id, nom, chaine, ko, m.nb));
            }
            frequents.add(new LigneClassement(id, nom, chaine, m.nb, m.nb));
        }
        Map<String, List<LigneClassement>> res = new LinkedHashMap<>();
        res.put("jobsLongs", top(longs));
        res.put("jobsEchecs", top(echecs));
        res.put("jobsRetards", top(retards));
        res.put("jobsFrequents", top(frequents));
        res.put("chainesEchecs", chainesEchecs);
        return res;
    }

    private static List<LigneClassement> top(List<LigneClassement> lignes) {
        return lignes.stream().sorted(Comparator.comparingLong(LigneClassement::valeur).reversed()
                .thenComparingLong(LigneClassement::id)).limit(TAILLE_CLASSEMENT).toList();
    }

    // ---- en cours (lecture directe dans run) ---------------------------------------------------------------------

    /** Runs PENDING / RUNNING, lus dans {@code run} : filtres de dimension et droits, mais pas la période. */
    private EnCours enCours(FiltresRuns f, AppAuth.Acces acces) {
        if (lecteur.actif()) {
            return enCoursDuMagasin(f, acces);
        }
        StringBuilder where = new StringBuilder(" where r.status in ('PENDING', 'RUNNING')");
        List<Object> params = new ArrayList<>();
        f.sql(where, params);
        FiltresRuns.restreindre(acces, where, params, Colonnes.RUN);
        String from = " from run r join production p on p.id = r.production_id join chain ch on ch.id = p.chain_id"
                + " join environment e on e.id = ch.environment_id"
                + " join job j on j.id = r.job_id";
        long[] compteurs = new long[2];
        Map<String, Long> parType = new LinkedHashMap<>();
        Instant[] plusAncien = new Instant[1];
        jdbc.query("select r.status, j.type, count(*), min(r.started_at)" + from + where + " group by r.status, j.type",
                rs -> {
                    long n = rs.getLong(3);
                    if ("RUNNING".equals(rs.getString(1))) {
                        compteurs[1] += n;
                        parType.merge(rs.getString(2), n, Long::sum);
                        Timestamp debut = rs.getTimestamp(4);
                        if (debut != null && (plusAncien[0] == null || debut.toInstant().isBefore(plusAncien[0]))) {
                            plusAncien[0] = debut.toInstant();
                        }
                    } else {
                        compteurs[0] += n;
                    }
                }, params.toArray());
        List<ParAgent> agents = jdbc.query("select r.agent_id, ag.nom, count(*) as n" + from
                        + " join agent ag on ag.id = r.agent_id" + where + " and r.status = 'RUNNING'"
                        + " group by r.agent_id, ag.nom order by n desc, r.agent_id",
                (rs, i) -> new ParAgent(rs.getLong(1), rs.getString(2), rs.getLong(3)), params.toArray());
        List<ParInstance> instances = jdbc.query("select r.instance_id, count(*) as n" + from + where
                        + " and r.status = 'RUNNING' and r.instance_id is not null group by r.instance_id"
                        + " order by n desc, r.instance_id",
                (rs, i) -> new ParInstance(rs.getString(1), rs.getLong(2)), params.toArray());
        return new EnCours(compteurs[0], compteurs[1], parType, agents, instances, plusAncien[0]);
    }

    /**
     * Mode redis : les runs PENDING / RUNNING vivent dans le magasin d'exécution (jamais dans l'archive), mêmes filtres de
     * dimension et mêmes droits que la requête SQL, sans la période.
     */
    private EnCours enCoursDuMagasin(FiltresRuns f, AppAuth.Acces acces) {
        long enAttente = 0;
        long enCours = 0;
        Map<String, Long> parType = new java.util.TreeMap<>();
        Instant plusAncien = null;
        Map<Long, Long> parAgentId = new HashMap<>();
        Map<String, Long> parInstanceId = new HashMap<>();
        for (var p : lecteur.productions(new java.util.HashSet<>(f.chaines()))) {
            if (!FiltresRunsMemoire.autorise(acces, p)) {
                continue;
            }
            for (var r : p.runs()) {
                if ((r.statut() != com.homelab.app.domain.RunStatus.PENDING && r.statut() != com.homelab.app.domain.RunStatus.RUNNING)
                        || !FiltresRunsMemoire.dimensions(f, p, r)) {
                    continue;
                }
                if (r.statut() == com.homelab.app.domain.RunStatus.PENDING) {
                    enAttente++;
                    continue;
                }
                enCours++;
                parType.merge(r.type().name(), 1L, Long::sum);
                if (r.debut() != null && (plusAncien == null || r.debut().isBefore(plusAncien))) {
                    plusAncien = r.debut();
                }
                if (r.agentId() != null) {
                    parAgentId.merge(r.agentId(), 1L, Long::sum);
                }
                if (r.instance() != null) {
                    parInstanceId.merge(r.instance(), 1L, Long::sum);
                }
            }
        }
        Map<Long, String> noms = lecteur.nomsDesAgents(parAgentId.keySet());
        List<ParAgent> agents = parAgentId.entrySet().stream().filter(e -> noms.containsKey(e.getKey()))
                .map(e -> new ParAgent(e.getKey(), noms.get(e.getKey()), e.getValue()))
                .sorted(Comparator.comparingLong(ParAgent::n).reversed().thenComparingLong(ParAgent::id)).toList();
        List<ParInstance> instances = parInstanceId.entrySet().stream().map(e -> new ParInstance(e.getKey(), e.getValue()))
                .sorted(Comparator.comparingLong(ParInstance::n).reversed().thenComparing(ParInstance::id)).toList();
        return new EnCours(enAttente, enCours, parType, agents, instances, plusAncien);
    }

    // ---- utilitaires ---------------------------------------------------------------------------------------------

    private static Long arrondi(Double v) {
        return v == null ? null : Math.round(v);
    }

    private static long somme(long[] v) {
        long s = 0;
        for (long n : v) {
            s += n;
        }
        return s;
    }

    private static List<Long> liste(long[] v) {
        List<Long> res = new ArrayList<>(v.length);
        for (long n : v) {
            res.add(n);
        }
        return res;
    }

    /** Bornes hautes pour le contrat : la dernière tranche, ouverte, est {@code null}. */
    private static List<Long> bornes(long[] bornes) {
        List<Long> res = new ArrayList<>(bornes.length);
        for (int i = 0; i < bornes.length - 1; i++) {
            res.add(bornes[i]);
        }
        res.add(null);
        return res;
    }
}
