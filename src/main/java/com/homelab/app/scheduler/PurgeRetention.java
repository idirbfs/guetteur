package com.homelab.app.scheduler;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Rétention des données (jalon 5) : supprime par lots bornés, en petites transactions, les productions terminées (runs
 * compris), les sorties de runs, l'audit et les propositions décidées plus vieux que les durées de
 * {@code scheduler.retention.*}. Jamais une production {@code PENDING}/{@code RUNNING}.
 * <p>
 * Le passage automatique tourne sur un thread à part (jamais le pool {@code @Scheduled} qu'utilise le tick) et
 * seulement sur la réplique porteuse du lease moteur. Un passage manuel ({@link #executer}) est possible sur n'importe
 * quelle réplique : les suppressions sont idempotentes et le statut des productions est verrouillé et revérifié dans la
 * transaction de chaque lot.
 */
@Service
public class PurgeRetention {

    private static final Logger log = LoggerFactory.getLogger(PurgeRetention.class);

    /** Plancher de {@code productions-jours} : le rattrapage regarde 48 h, une production purgée ne doit pas être régénérée. */
    static final int PRODUCTIONS_JOURS_MIN = 7;
    private static final int HISTORIQUE_MAX = 500;
    private static final String TERMINALES = RunStatus.enSql(ProductionStatus.TERMINAUX);

    public static final String AUTO = "AUTO";
    public static final String MANUEL = "MANUEL";

    /** Compteurs d'un passage. */
    public record Passage(Instant debut, Instant fin, String instance, String declencheur,
                          long productions, long runs, long sorties, long audit, long propositions, int erreurs) {
    }

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate nomme;
    private final TransactionTemplate tx;
    private final SchedulerProperties proprietes;
    private final LeaseService lease;
    private final ClockService horloge;
    private final MeterRegistry registre;
    private final Timer duree;
    private final Counter erreurs;
    private final AtomicBoolean enCours = new AtomicBoolean();
    private ScheduledExecutorService fil;

    public PurgeRetention(JdbcTemplate jdbc, PlatformTransactionManager transactions, SchedulerProperties proprietes,
                          LeaseService lease, ClockService horloge, MeterRegistry registre) {
        this.jdbc = jdbc;
        this.nomme = new NamedParameterJdbcTemplate(jdbc);
        this.tx = new TransactionTemplate(transactions);
        this.proprietes = proprietes;
        this.lease = lease;
        this.horloge = horloge;
        this.registre = registre;
        this.duree = Timer.builder("scheduler_retention_duration_seconds")
                .description("Durée d'un passage de rétention").register(registre);
        this.erreurs = Counter.builder("scheduler_retention_errors_total")
                .description("Lots de purge en échec").register(registre);
    }

    @PostConstruct
    void demarrer() {
        SchedulerProperties.Retention r = proprietes.getRetention();
        if (!r.isEnabled() || !proprietes.isEnabled()) {
            return;
        }
        fil = Executors.newSingleThreadScheduledExecutor(t -> {
            Thread th = new Thread(t, "retention");
            th.setDaemon(true);
            return th;
        });
        long periode = Math.max(1, r.getIntervalleMinutes());
        fil.scheduleWithFixedDelay(this::passageAutomatique, Math.min(5, periode), periode, TimeUnit.MINUTES);
    }

    @PreDestroy
    void arreter() {
        if (fil != null) {
            fil.shutdownNow();
        }
    }

    /** Passage planifié : seulement si cette réplique détient le lease moteur ; ne lève jamais d'exception. */
    public void passageAutomatique() {
        try {
            if (!lease.acquireEngineTick(proprietes.getLeaseTtlMs())) {
                return;
            }
            executer(AUTO);
        } catch (RuntimeException e) {
            log.warn("Passage de rétention interrompu : {}", e.toString());
        }
    }

    /** @return le bilan du passage, ou null si un passage tourne déjà sur cette réplique */
    public Passage executer(String declencheur) {
        if (!enCours.compareAndSet(false, true)) {
            return null;
        }
        try {
            return passage(declencheur);
        } finally {
            enCours.set(false);
        }
    }

    private Passage passage(String declencheur) {
        SchedulerProperties.Retention r = proprietes.getRetention();
        Instant debut = horloge.now();
        long t0 = System.nanoTime();
        int[] err = {0};
        long[] prodRuns = {0, 0};
        if (r.getProductionsJours() > 0) {
            Instant seuil = debut.minus(Duration.ofDays(Math.max(PRODUCTIONS_JOURS_MIN, r.getProductionsJours())));
            purgerProductions(seuil, r, prodRuns, err);
        }
        long sorties = r.getLogsJours() > 0
                ? lots("sorties", r, err, () -> viderSorties(debut.minus(Duration.ofDays(r.getLogsJours())), r.getLotTaille()))
                : 0;
        long audit = r.getAuditJours() > 0
                ? lots("audit", r, err, () -> supprimerAudit(debut.minus(Duration.ofDays(r.getAuditJours())), r.getLotTaille()))
                : 0;
        long propositions = r.getPropositionsJours() > 0
                ? lots("propositions", r, err,
                        () -> supprimerPropositions(debut.minus(Duration.ofDays(r.getPropositionsJours())), r.getLotTaille()))
                : 0;
        Instant fin = horloge.now();
        Passage p = new Passage(debut, fin, lease.instanceId(), declencheur, prodRuns[0], prodRuns[1], sorties, audit,
                propositions, err[0]);
        duree.record(System.nanoTime() - t0, TimeUnit.NANOSECONDS);
        compter("productions", p.productions());
        compter("runs", p.runs());
        compter("sorties", p.sorties());
        compter("audit", p.audit());
        compter("propositions", p.propositions());
        try {
            enregistrer(p);
        } catch (RuntimeException e) {
            log.warn("Historique de rétention non écrit : {}", e.toString());
        }
        if (p.productions() + p.sorties() + p.audit() + p.propositions() + p.erreurs() > 0) {
            log.info("Rétention ({}) : {} productions, {} runs, {} sorties, {} lignes d'audit, {} propositions, {} erreur(s)",
                    declencheur, p.productions(), p.runs(), p.sorties(), p.audit(), p.propositions(), p.erreurs());
        }
        return p;
    }

    private void compter(String categorie, long n) {
        if (n > 0) {
            Counter.builder("scheduler_retention_purged_total").description("Lignes purgées par la rétention")
                    .tag("categorie", categorie).register(registre).increment(n);
        }
    }

    /** Enchaîne les lots d'une catégorie jusqu'à épuisement, plafond de lots ou erreur ; renvoie le total. */
    private long lots(String categorie, SchedulerProperties.Retention r, int[] err, Supplier<Integer> lot) {
        long total = 0;
        for (int i = 0; i < Math.max(1, r.getMaxLotsParPassage()); i++) {
            int n;
            try {
                Integer v = tx.execute(s -> lot.get());
                n = v == null ? 0 : v;
            } catch (RuntimeException e) {
                err[0]++;
                erreurs.increment();
                log.warn("Purge « {} » : lot annulé ({})", categorie, e.toString());
                break;
            }
            total += n;
            if (n < r.getLotTaille()) {
                break;
            }
            pause(r);
        }
        return total;
    }

    private void purgerProductions(Instant seuil, SchedulerProperties.Retention r, long[] prodRuns, int[] err) {
        for (int i = 0; i < Math.max(1, r.getMaxLotsParPassage()); i++) {
            long[] n;
            try {
                n = tx.execute(s -> lotProductions(seuil, r.getLotTaille()));
            } catch (RuntimeException e) {
                err[0]++;
                erreurs.increment();
                log.warn("Purge « productions » : lot annulé ({})", e.toString());
                return;
            }
            if (n == null || n[0] == 0) {
                return;
            }
            prodRuns[0] += n[0];
            prodRuns[1] += n[1];
            if (n[0] < r.getLotTaille()) {
                return;
            }
            pause(r);
        }
    }

    /** Un lot : verrouille les productions terminées éligibles (statut revérifié), supprime leurs runs puis elles. */
    private long[] lotProductions(Instant seuil, int taille) {
        Timestamp t = Timestamp.from(seuil);
        List<Long> ids = jdbc.queryForList("SELECT id FROM production WHERE status IN (" + TERMINALES + ") "
                + "AND (ended_at < ? OR (ended_at IS NULL AND started_at < ?)) ORDER BY id LIMIT ? FOR UPDATE",
                Long.class, t, t, taille);
        if (ids.isEmpty()) {
            return new long[]{0, 0};
        }
        MapSqlParameterSource p = new MapSqlParameterSource("ids", ids);
        int runs = nomme.update("DELETE FROM run WHERE production_id IN (:ids)", p);
        // plus de cascade ni de SET NULL depuis V49 : variables d'entrée supprimées, appels de webhook détachés
        nomme.update("DELETE FROM production_variable WHERE production_id IN (:ids)", p);
        nomme.update("UPDATE webhook_appel SET production_id = NULL WHERE production_id IN (:ids)", p);
        int productions = nomme.update("DELETE FROM production WHERE id IN (:ids)", p);
        return new long[]{productions, runs};
    }

    private int viderSorties(Instant seuil, int taille) {
        return jdbc.update("UPDATE run SET output_ref = NULL WHERE id IN (SELECT id FROM run WHERE output_ref IS NOT NULL "
                + "AND ended_at < ? AND output_ref NOT LIKE ? LIMIT ?)",
                Timestamp.from(seuil), SousChaineService.PREFIXE_REF + "%", taille);
    }

    private int supprimerAudit(Instant seuil, int taille) {
        return jdbc.update("DELETE FROM audit_log WHERE id IN (SELECT id FROM audit_log WHERE ts < ? LIMIT ?)",
                Timestamp.from(seuil), taille);
    }

    private int supprimerPropositions(Instant seuil, int taille) {
        return jdbc.update("DELETE FROM chain_proposal WHERE id IN (SELECT id FROM chain_proposal WHERE "
                + "status IN ('PUBLISHED','WITHDRAWN','REJECTED') AND COALESCE(decided_at, created_at) < ? LIMIT ?)",
                Timestamp.from(seuil), taille);
    }

    private void pause(SchedulerProperties.Retention r) {
        if (r.getPauseEntreLotsMs() <= 0) {
            return;
        }
        try {
            Thread.sleep(r.getPauseEntreLotsMs());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void enregistrer(Passage p) {
        tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO retention_passage (debut, fin, instance, declencheur, productions, runs, sorties, audit, "
                    + "propositions, erreurs) VALUES (?,?,?,?,?,?,?,?,?,?)", Timestamp.from(p.debut()), Timestamp.from(p.fin()),
                    p.instance(), p.declencheur(), p.productions(), p.runs(), p.sorties(), p.audit(), p.propositions(), p.erreurs());
            jdbc.update("DELETE FROM retention_passage WHERE id NOT IN (SELECT id FROM "
                    + "(SELECT id FROM retention_passage ORDER BY id DESC LIMIT " + HISTORIQUE_MAX + ") t)");
        });
    }

    /** Dernier passage connu, quelle que soit la réplique qui l'a fait ; null si aucun. */
    public Passage dernierPassage() {
        List<Passage> l = jdbc.query("SELECT debut, fin, instance, declencheur, productions, runs, sorties, audit, propositions, "
                + "erreurs FROM retention_passage ORDER BY id DESC LIMIT 1", (rs, i) -> new Passage(
                rs.getTimestamp("debut").toInstant(), rs.getTimestamp("fin").toInstant(), rs.getString("instance"),
                rs.getString("declencheur"), rs.getLong("productions"), rs.getLong("runs"), rs.getLong("sorties"),
                rs.getLong("audit"), rs.getLong("propositions"), rs.getInt("erreurs")));
        return l.isEmpty() ? null : l.get(0);
    }
}
