package com.homelab.app.runs;

import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.LeaseService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cumul incrémental des runs (spec page Runs §4.1) : agrège les runs terminés dans {@code run_stat_minute / heure / jour}
 * (nombre, relances, durées, retards, histogrammes) et les démarrages dans la table minute (statut pseudo
 * {@code DEMARRE}). Seule la réplique porteuse du lease moteur cumule ({@link LeaseService#estPorteur()}, lecture sans
 * effet).
 * <p>
 * Les fins sont lues selon {@code fin_enregistree_le} dans {@code ]filigrane, maintenant - marge]} ({@code scheduler.runs.cumul-marge-ms}, 2 min par défaut : {@code fin_enregistree_le}
 * est posé au moment du CAS et non au commit, une transaction longue peut commiter bien après), par lots ordonnés
 * {@code (fin_enregistree_le, id)} avec pagination par clé composée (un lot qui s'arrête au milieu de runs à horodatage
 * égal ne perd rien). Le filigrane ({@code run_stat_filigrane}) avance dans la MÊME transaction que les cumuls d'un lot,
 * sous {@code SELECT ... FOR UPDATE} de sa ligne : un changement de leader en plein passage ne compte rien deux fois.
 * Au premier passage, l'historique déjà en base est rattrapé par lots (progression par id persistée, reprise sans double
 * compte après un arrêt).
 */
@Component
public class CumulRuns {

    private static final Logger log = LoggerFactory.getLogger(CumulRuns.class);

    static final String FINS = "fins";
    static final String DEMARRES = "demarres";
    static final String HISTORIQUE = "historique";
    static final String STATUT_DEMARRE = "DEMARRE";
    private static final String TERMINAUX = RunStatus.enSql(RunStatus.TERMINAUX);

    private static final String[] MESURES = {"nb", "nb_relances", "somme_duree_ms", "max_duree_ms", "nb_retard",
            "somme_retard_ms", "max_retard_ms"};
    private static final int NB_MESURES = MESURES.length + 2 * Tranches.NB;
    private static final int I_NB = 0, I_RELANCES = 1, I_SOMME_DUREE = 2, I_MAX_DUREE = 3, I_NB_RETARD = 4,
            I_SOMME_RETARD = 5, I_MAX_RETARD = 6, I_D = 7, I_R = 7 + Tranches.NB;

    private static final String SELECT_RUN = "select r.id, r.status, r.attempt, r.started_at, r.ended_at,"
            + " r.fin_enregistree_le, r.retard_ms, r.job_id, r.agent_id, r.instance_id, p.chain_id, j.type"
            + " from run r join production p on p.id = r.production_id join job j on j.id = r.job_id where ";

    private record Ligne(long id, String statut, int tentative, Instant debut, Instant fin, Instant finEnregistree,
                         Long retardMs, long jobId, long agentId, String instanceId, long chaineId, String type) {
    }

    private record Filigrane(Instant valeur, long dernierId) {
    }

    /**
     * Run archivé à cumuler (mode redis : l'archive écrit {@code run} et ces cumuls dans la même transaction, sans relire la
     * table). {@code agentId} vaut 0 sans agent, {@code instanceId} est vide ou nul sans instance.
     */
    public record LigneStat(long id, String statut, int tentative, Instant debut, Instant fin, Instant finEnregistree,
                            Long retardMs, long jobId, long agentId, String instanceId, long chaineId, String type) {
    }

    private record Cle(String table, Instant tranche, long chaineId, long jobId, String type, long agentId,
                       String instanceId, String statut) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final LeaseService lease;
    private final ClockService horloge;
    private final long periodeMs;
    private final int lot;
    private final Duration marge;
    /** Mode redis : les cumuls viennent de l'archive ({@link #cumulerArchive}), la table {@code run} n'est plus parcourue. */
    private final boolean parArchive;
    private final ReentrantLock verrou = new ReentrantLock();
    private ScheduledExecutorService fil;
    private volatile Instant dernierePurge = Instant.EPOCH;

    @Autowired
    CumulRuns(JdbcTemplate jdbc, PlatformTransactionManager transactions, LeaseService lease, ClockService horloge,
              SchedulerProperties properties) {
        this(jdbc, transactions, lease, horloge, properties.getRuns().getCumulMs(), properties.getRuns().getCumulLot(),
                properties.getRuns().getCumulMargeMs(), "redis".equals(properties.getMoteur().getMode()));
    }

    /** Réglages explicites (tests). */
    CumulRuns(JdbcTemplate jdbc, PlatformTransactionManager transactions, LeaseService lease, ClockService horloge,
              long periodeMs, int lot, long margeMs) {
        this(jdbc, transactions, lease, horloge, periodeMs, lot, margeMs, false);
    }

    private CumulRuns(JdbcTemplate jdbc, PlatformTransactionManager transactions, LeaseService lease, ClockService horloge,
                      long periodeMs, int lot, long margeMs, boolean parArchive) {
        this.parArchive = parArchive;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.lease = lease;
        this.horloge = horloge;
        this.periodeMs = periodeMs;
        this.lot = Math.max(1, lot);
        this.marge = Duration.ofMillis(Math.max(0, margeMs));
    }

    @PostConstruct
    void demarrer() {
        if (periodeMs <= 0) {
            return;
        }
        fil = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cumul-runs");
            t.setDaemon(true);
            return t;
        });
        fil.scheduleWithFixedDelay(this::passageAutomatique, periodeMs, periodeMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (fil != null) {
            fil.shutdownNow();
        }
    }

    /** Passage planifié : ne lève jamais (un échec est journalisé, le suivant reprend au filigrane). */
    void passageAutomatique() {
        try {
            passer();
        } catch (RuntimeException e) {
            log.warn("Cumul des runs interrompu : {}", e.toString());
        }
    }

    /**
     * Un passage : historique (premier passage seulement), puis fins, puis démarrages ; purge des cumuls au plus une fois
     * par heure. Ne fait rien si cette instance n'est pas porteuse du lease moteur.
     *
     * @return nombre de runs terminés cumulés (les démarrages ne comptent pas)
     */
    public int passer() {
        if (!lease.estPorteur() || !verrou.tryLock()) {
            return 0;
        }
        try {
            if (parArchive) {
                purger(); // les cumuls sont écrits par l'archive (cumulerArchive) : rien à relire dans run
                return 0;
            }
            int total = 0;
            if (!existe(FINS)) {
                total += rattraperHistorique();
            }
            total += cumulerParFiligrane(FINS);
            cumulerParFiligrane(DEMARRES);
            purger();
            return total;
        } finally {
            verrou.unlock();
        }
    }

    /**
     * Cumule des runs qui viennent d'être archivés : fins (runs terminaux, à leur heure de fin) et démarrages (runs qui ont un
     * début), mêmes règles que le parcours de {@code run}. À appeler dans la transaction qui écrit les runs : un run n'est
     * jamais compté deux fois (l'archive n'appelle que pour une production nouvellement insérée).
     */
    public void cumulerArchive(List<LigneStat> lignes) {
        Map<Cle, long[]> cumul = new HashMap<>();
        for (LigneStat s : lignes) {
            Ligne l = new Ligne(s.id(), s.statut(), s.tentative(), s.debut(), s.fin(), s.finEnregistree(), s.retardMs(),
                    s.jobId(), s.agentId(), s.instanceId(), s.chaineId(), s.type());
            Instant t = s.fin() != null ? s.fin() : s.finEnregistree();
            if (t != null && RunStatus.TERMINAUX.contains(RunStatus.valueOf(s.statut()))) {
                ajouterFin(cumul, l, t);
            }
            if (s.debut() != null) {
                ajouterDemarrage(cumul, l);
            }
        }
        if (!cumul.isEmpty()) {
            ecrire(cumul);
        }
    }

    /** Filigrane des fins : fin_enregistree_le du dernier run cumulé (nul tant que rien n'a été cumulé). */
    public Instant filigrane() {
        List<Timestamp> l = jdbc.query("select valeur from run_stat_filigrane where mesure = ?",
                (rs, i) -> rs.getTimestamp(1), FINS);
        return l.isEmpty() ? null : l.get(0).toInstant();
    }

    private boolean existe(String mesure) {
        Integer n = jdbc.queryForObject("select count(*) from run_stat_filigrane where mesure = ?", Integer.class, mesure);
        return n != null && n > 0;
    }

    // ---- historique ---------------------------------------------------------------------------------------------

    /** Cumule par lots les runs terminés existants ; à la fin crée les filigranes {@code fins} et {@code demarres} = t0. */
    private int rattraperHistorique() {
        int total = 0;
        while (lease.estPorteur()) {
            Integer n = tx.execute(statut -> lotHistorique());
            if (n == null || n < 0) {
                break; // terminé (ou déjà fait par une autre instance)
            }
            total += n;
        }
        return total;
    }

    /** @return nombre de runs lus, ou -1 si l'historique est terminé (filigranes créés) */
    int lotHistorique() {
        if (existe(FINS)) {
            return -1;
        }
        Filigrane f = verrouiller(HISTORIQUE);
        // deux leaders qui se chevauchent : l'autre a pu terminer l'historique pendant qu'on attendait le verrou
        if (existe(FINS)) {
            return -1;
        }
        if (f == null) {
            Instant t0 = horloge.now().minus(marge);
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", HISTORIQUE,
                    Timestamp.from(t0));
            f = new Filigrane(t0, 0);
        }
        Instant t0 = f.valeur();
        List<Ligne> lignes = jdbc.query(SELECT_RUN + "r.status in (" + TERMINAUX + ") and r.id > ?"
                        + " and (r.fin_enregistree_le is null or r.fin_enregistree_le <= ?) order by r.id limit ?",
                (rs, i) -> ligne(rs), f.dernierId(), Timestamp.from(t0), lot);
        Map<Cle, long[]> cumul = new HashMap<>();
        for (Ligne l : lignes) {
            Instant t = l.fin() != null ? l.fin() : l.finEnregistree();
            if (t != null) {
                ajouterFin(cumul, l, t);
            }
        }
        ecrire(cumul);
        if (lignes.size() < lot) {
            if (!lignes.isEmpty()) {
                jdbc.update("update run_stat_filigrane set dernier_id = ? where mesure = ?",
                        lignes.get(lignes.size() - 1).id(), HISTORIQUE);
            }
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, ?)", FINS,
                    Timestamp.from(t0), Long.MAX_VALUE);
            if (!existe(DEMARRES)) {
                jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, ?)", DEMARRES,
                        Timestamp.from(t0), Long.MAX_VALUE);
            }
            return lignes.size();
        }
        jdbc.update("update run_stat_filigrane set dernier_id = ? where mesure = ?", lignes.get(lignes.size() - 1).id(),
                HISTORIQUE);
        return lignes.size();
    }

    // ---- fins et démarrages -------------------------------------------------------------------------------------

    /** Cumule les lots successifs de {@code fins} ou {@code demarres} jusqu'à épuisement. */
    private int cumulerParFiligrane(String mesure) {
        int total = 0;
        while (lease.estPorteur()) {
            Integer n = tx.execute(statut -> unLot(mesure));
            if (n == null || n == 0) {
                break;
            }
            total += n;
            if (n < lot) {
                break;
            }
        }
        return total;
    }

    private int unLot(String mesure) {
        Filigrane f = verrouiller(mesure);
        if (f == null) {
            if (FINS.equals(mesure) || !existe(FINS)) {
                return 0;
            }
            // démarrages sans filigrane (base antérieure) : pas de rattrapage, on part de maintenant - marge
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, ?)", mesure,
                    Timestamp.from(horloge.now().minus(marge)), Long.MAX_VALUE);
            return 0;
        }
        boolean fins = FINS.equals(mesure);
        String col = fins ? "r.fin_enregistree_le" : "r.started_at";
        Timestamp w = Timestamp.from(f.valeur());
        Timestamp borne = Timestamp.from(horloge.now().minus(marge));
        List<Ligne> lignes = jdbc.query(SELECT_RUN + (fins ? "r.status in (" + TERMINAUX + ") and " : "")
                        + "(" + col + " > ? or (" + col + " = ? and r.id > ?)) and " + col + " <= ?"
                        + " order by " + col + ", r.id limit ?",
                (rs, i) -> ligne(rs), w, w, f.dernierId(), borne, lot);
        if (lignes.isEmpty()) {
            return 0;
        }
        Map<Cle, long[]> cumul = new HashMap<>();
        for (Ligne l : lignes) {
            if (fins) {
                ajouterFin(cumul, l, l.fin() != null ? l.fin() : l.finEnregistree());
            } else {
                ajouterDemarrage(cumul, l);
            }
        }
        ecrire(cumul);
        Ligne derniere = lignes.get(lignes.size() - 1);
        Instant h = fins ? derniere.finEnregistree() : derniere.debut();
        jdbc.update("update run_stat_filigrane set valeur = ?, dernier_id = ? where mesure = ?", Timestamp.from(h),
                derniere.id(), mesure);
        return lignes.size();
    }

    /** Lit la ligne de filigrane en la verrouillant jusqu'à la fin de la transaction ; null si absente. */
    private Filigrane verrouiller(String mesure) {
        List<Filigrane> l = jdbc.query("select valeur, dernier_id from run_stat_filigrane where mesure = ? for update",
                (rs, i) -> new Filigrane(rs.getTimestamp(1).toInstant(), rs.getLong(2)), mesure);
        return l.isEmpty() ? null : l.get(0);
    }

    private static Ligne ligne(java.sql.ResultSet rs) throws SQLException {
        return new Ligne(rs.getLong("id"), rs.getString("status"), rs.getInt("attempt"), instant(rs, "started_at"),
                instant(rs, "ended_at"), instant(rs, "fin_enregistree_le"), (Long) rs.getObject("retard_ms"),
                rs.getLong("job_id"), rs.getLong("agent_id"), rs.getString("instance_id"), rs.getLong("chain_id"),
                rs.getString("type"));
    }

    private static Instant instant(java.sql.ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    // ---- agrégation en mémoire ----------------------------------------------------------------------------------

    private void ajouterFin(Map<Cle, long[]> cumul, Ligne l, Instant t) {
        for (String table : new String[]{"run_stat_minute", "run_stat_heure", "run_stat_jour"}) {
            long[] v = cumul.computeIfAbsent(cle(table, l, tranche(table, t), l.statut()), k -> new long[NB_MESURES]);
            v[I_NB]++;
            if (l.tentative() > 1) {
                v[I_RELANCES]++;
            }
            if (l.debut() != null && l.fin() != null) {
                long d = Math.max(0, Duration.between(l.debut(), l.fin()).toMillis());
                v[I_SOMME_DUREE] += d;
                v[I_MAX_DUREE] = Math.max(v[I_MAX_DUREE], d);
                v[I_D + Tranches.indexDuree(d)]++;
            }
            if (l.retardMs() != null) {
                long r = l.retardMs();
                v[I_NB_RETARD]++;
                v[I_SOMME_RETARD] += r;
                v[I_MAX_RETARD] = Math.max(v[I_MAX_RETARD], r);
                v[I_R + Tranches.indexRetard(r)]++;
            }
        }
    }

    private void ajouterDemarrage(Map<Cle, long[]> cumul, Ligne l) {
        long[] v = cumul.computeIfAbsent(cle("run_stat_minute", l, tranche("run_stat_minute", l.debut()), STATUT_DEMARRE),
                k -> new long[NB_MESURES]);
        v[I_NB]++;
    }

    private Cle cle(String table, Ligne l, Instant tranche, String statut) {
        boolean minute = "run_stat_minute".equals(table);
        return new Cle(table, tranche, l.chaineId(), minute ? 0 : l.jobId(), l.type(), minute ? 0 : l.agentId(),
                minute || l.instanceId() == null ? "" : l.instanceId(), statut);
    }

    private Instant tranche(String table, Instant t) {
        return switch (table) {
            case "run_stat_minute" -> t.truncatedTo(ChronoUnit.MINUTES);
            case "run_stat_heure" -> t.truncatedTo(ChronoUnit.HOURS);
            default -> t.atZone(horloge.zone()).toLocalDate().atStartOfDay(horloge.zone()).toInstant();
        };
    }

    // ---- écriture (upsert portable H2 / PostgreSQL) -------------------------------------------------------------

    private void ecrire(Map<Cle, long[]> cumul) {
        for (String table : new String[]{"run_stat_minute", "run_stat_heure", "run_stat_jour"}) {
            List<Map.Entry<Cle, long[]>> entrees = new ArrayList<>();
            for (Map.Entry<Cle, long[]> e : cumul.entrySet()) {
                if (e.getKey().table().equals(table)) {
                    entrees.add(e);
                }
            }
            if (!entrees.isEmpty()) {
                // Ordre déterministe : deux transactions d'archive concurrentes verrouillent les lignes de cumul dans le même
                // ordre (pas d'interblocage) et l'accès à l'index est séquentiel.
                entrees.sort(java.util.Comparator
                        .comparing((Map.Entry<Cle, long[]> e) -> e.getKey().tranche())
                        .thenComparingLong(e -> e.getKey().chaineId())
                        .thenComparingLong(e -> e.getKey().jobId())
                        .thenComparingLong(e -> e.getKey().agentId())
                        .thenComparing(e -> e.getKey().instanceId())
                        .thenComparing(e -> e.getKey().statut()));
                upsert(table, entrees);
            }
        }
    }

    private static List<String> colonnesMesures() {
        List<String> c = new ArrayList<>(List.of(MESURES));
        for (int i = 0; i < Tranches.NB; i++) {
            c.add(Tranches.colonne('d', i));
        }
        for (int i = 0; i < Tranches.NB; i++) {
            c.add(Tranches.colonne('r', i));
        }
        return c;
    }

    private static List<String> colonnesCle(String table) {
        return "run_stat_minute".equals(table)
                ? List.of("tranche", "chain_id", "job_type", "statut")
                : List.of("tranche", "chain_id", "job_id", "job_type", "agent_id", "instance_id", "statut");
    }

    private static Object valeurCle(String col, Cle k) {
        return switch (col) {
            case "tranche" -> Timestamp.from(k.tranche());
            case "chain_id" -> k.chaineId();
            case "job_id" -> k.jobId();
            case "job_type" -> k.type();
            case "agent_id" -> k.agentId();
            case "instance_id" -> k.instanceId();
            default -> k.statut();
        };
    }

    private void upsert(String table, List<Map.Entry<Cle, long[]>> entrees) {
        List<String> mesures = colonnesMesures();
        List<String> cles = colonnesCle(table);
        StringBuilder maj = new StringBuilder("update " + table + " set ");
        for (int i = 0; i < mesures.size(); i++) {
            String m = mesures.get(i);
            maj.append(i > 0 ? ", " : "");
            if (m.startsWith("max_")) {
                maj.append(m).append(" = GREATEST(").append(m).append(", ?)");
            } else {
                maj.append(m).append(" = ").append(m).append(" + ?");
            }
        }
        maj.append(" where ");
        for (int i = 0; i < cles.size(); i++) {
            maj.append(i > 0 ? " and " : "").append(cles.get(i)).append(" = ?");
        }
        int[] touches = jdbc.batchUpdate(maj.toString(), new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                Map.Entry<Cle, long[]> e = entrees.get(i);
                int p = 1;
                for (long v : e.getValue()) {
                    ps.setLong(p++, v);
                }
                for (String c : cles) {
                    ps.setObject(p++, valeurCle(c, e.getKey()));
                }
            }

            @Override
            public int getBatchSize() {
                return entrees.size();
            }
        });
        List<Map.Entry<Cle, long[]>> absentes = new ArrayList<>();
        for (int i = 0; i < touches.length; i++) {
            if (touches[i] == 0) {
                absentes.add(entrees.get(i));
            }
        }
        if (absentes.isEmpty()) {
            return;
        }
        List<String> toutes = new ArrayList<>(cles);
        toutes.addAll(mesures);
        String ins = "insert into " + table + " (" + String.join(", ", toutes) + ") values ("
                + "?, ".repeat(toutes.size() - 1) + "?)";
        jdbc.batchUpdate(ins, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                Map.Entry<Cle, long[]> e = absentes.get(i);
                int p = 1;
                for (String c : cles) {
                    ps.setObject(p++, valeurCle(c, e.getKey()));
                }
                for (long v : e.getValue()) {
                    ps.setLong(p++, v);
                }
            }

            @Override
            public int getBatchSize() {
                return absentes.size();
            }
        });
    }

    // ---- purge --------------------------------------------------------------------------------------------------

    /** Purge des cumuls au plus une fois par heure : minute > 48 h, heure > 14 jours, jour > 400 jours. */
    private void purger() {
        Instant now = horloge.now();
        if (Duration.between(dernierePurge, now).compareTo(Duration.ofHours(1)) < 0) {
            return;
        }
        dernierePurge = now;
        // durées partagées avec les lectures (StatistiquesRuns, FiltresRuns) : une seule source par table
        jdbc.update("delete from run_stat_minute where tranche < ?",
                Timestamp.from(now.minus(StatistiquesRuns.RETENTION_MINUTE)));
        jdbc.update("delete from run_stat_heure where tranche < ?",
                Timestamp.from(now.minus(StatistiquesRuns.PERIODE_MAX_HEURE)));
        jdbc.update("delete from run_stat_jour where tranche < ?", Timestamp.from(now.minus(FiltresRuns.PERIODE_MAX)));
    }
}
