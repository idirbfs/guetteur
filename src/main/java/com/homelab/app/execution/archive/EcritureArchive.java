package com.homelab.app.execution.archive;

import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.runs.CumulRuns;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Écrit dans postgres l'archive d'une production terminée du magasin : la production, ses runs (un {@code INSERT} final
 * chacun) et les cumuls {@code run_stat_*}, dans UNE transaction. La production fait foi de l'idempotence : si elle existe
 * déjà ({@code ON CONFLICT DO NOTHING} renvoie 0), ni runs ni cumuls ne sont écrits, donc rien n'est compté deux fois.
 * Ne copie que les champs de {@link ProductionArchivable} : jamais de secret ni de payload.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class EcritureArchive {

    /** Résultat de l'archivage d'une production. */
    public enum Issue {
        /** Écrite par cet appel. */
        ARCHIVEE,
        /** Déjà dans postgres (rejeu, autre réplique) : rien n'a été écrit ni cumulé. */
        DEJA_ARCHIVEE,
        /** Chaîne supprimée entre-temps : rien n'est écrit (la production doit être purgée sans archive). */
        CHAINE_DISPARUE
    }

    private static final Logger log = LoggerFactory.getLogger(EcritureArchive.class);

    private static final String INSERT_PRODUCTION = "insert into production (id, chain_id, date_production, occurrence, status,"
            + " started_at, ended_at, parent_run_id, en_erreur, message_erreur, scheduled_at)"
            + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict do nothing";

    private static final String INSERT_RUN = "insert into run (id, production_id, chain_step_id, job_id, next_attempt_at,"
            + " started_at, ended_at, status, attempt, exit_code, output_ref, details, forced, skipped_by_operator,"
            + " lancement_id, instance_id, fin_enregistree_le, retard_ms, agent_id, remis_le, recu_le, motif_attente)"
            + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict do nothing";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CumulRuns cumuls;

    @Autowired
    public EcritureArchive(JdbcTemplate jdbc, PlatformTransactionManager transactions, CumulRuns cumuls) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.cumuls = cumuls;
    }

    /**
     * Archive plusieurs productions en une transaction. Une exception annule tout le lot (l'appelant rejoue alors une
     * production à la fois avec {@link #archiverUne}).
     */
    public Map<Long, Issue> archiverLot(List<ProductionArchivable> lot) {
        return tx.execute(statut -> ecrire(lot, true));
    }

    /**
     * Archive une production dans sa propre transaction. Une violation de clé étrangère sur l'agent, l'étape ou le parent est
     * rejouée une fois avec ces références à {@code NULL} (une référence disparue ne doit pas bloquer l'archive) ; si la
     * chaîne n'existe plus, rend {@link Issue#CHAINE_DISPARUE}. Toute autre exception remonte.
     */
    public Issue archiverUne(ProductionArchivable a) {
        try {
            return tx.execute(statut -> ecrire(List.of(a), true)).get(a.production().id());
        } catch (DataIntegrityViolationException e) {
            if (!chaineExiste(a.production().chaineId())) {
                return Issue.CHAINE_DISPARUE;
            }
            log.warn("Archive de la production {} : référence absente ({}), nouvel essai sans agent, étape ni parent",
                    a.production().id(), e.getMostSpecificCause().getClass().getSimpleName());
            return tx.execute(statut -> ecrire(List.of(a), false)).get(a.production().id());
        }
    }

    private boolean chaineExiste(long chaineId) {
        Integer n = jdbc.queryForObject("select count(*) from chain where id = ?", Integer.class, chaineId);
        return n != null && n > 0;
    }

    private Map<Long, Issue> ecrire(List<ProductionArchivable> lot, boolean references) {
        Map<Long, Issue> issues = new java.util.LinkedHashMap<>();
        List<ProductionArchivable> nouvelles = new ArrayList<>();
        for (ProductionArchivable a : lot) {
            EtatProduction p = a.production();
            int n = insererProduction(a, references);
            if (n == 1) {
                nouvelles.add(a);
                issues.put(p.id(), Issue.ARCHIVEE);
            } else {
                // même id déjà archivé, ou clé (chaîne, date, occurrence) déjà prise par une autre ligne : rien à écrire
                issues.put(p.id(), Issue.DEJA_ARCHIVEE);
                if (!existe(p.id())) {
                    log.warn("Production {} non archivée : la clé (chaîne {}, date {}, occurrence {}) existe déjà dans l'archive",
                            p.id(), p.chaineId(), p.date(), p.occurrence());
                }
            }
        }
        List<EtatRunEtChamps> runs = new ArrayList<>();
        List<CumulRuns.LigneStat> stats = new ArrayList<>();
        for (ProductionArchivable a : nouvelles) {
            for (ProductionArchivable.RunArchivable r : a.runs()) {
                runs.add(new EtatRunEtChamps(r.run(), r.champs()));
                stats.add(ligneStat(a.production(), r));
            }
        }
        insererRuns(runs, references);
        cumuls.cumulerArchive(stats);
        return issues;
    }

    private record EtatRunEtChamps(EtatRun run, Map<String, String> champs) {
    }

    private boolean existe(long productionId) {
        Integer n = jdbc.queryForObject("select count(*) from production where id = ?", Integer.class, productionId);
        return n != null && n > 0;
    }

    // ---- production ---------------------------------------------------------------------------------------------

    private int insererProduction(ProductionArchivable a, boolean references) {
        EtatProduction p = a.production();
        Map<String, String> c = a.champs();
        Instant debut = instant(c.get("debut"));
        Instant fin = instant(c.get("fin"));
        for (ProductionArchivable.RunArchivable r : a.runs()) {
            if (c.get("debut") == null && r.run().debut() != null && (debut == null || r.run().debut().isBefore(debut))) {
                debut = r.run().debut();
            }
            if (c.get("fin") == null && r.run().fin() != null && (fin == null || r.run().fin().isAfter(fin))) {
                fin = r.run().fin();
            }
        }
        Instant d = debut;
        Instant f = fin;
        Long parent = references ? nombre(c.get("parentRun")) : null;
        String message = c.get("messageErreur");
        if (message != null && message.length() > 500) {
            message = message.substring(0, 500);
        }
        String m = message == null || message.isEmpty() ? null : message;
        return jdbc.update(INSERT_PRODUCTION, (PreparedStatement ps) -> {
            ps.setLong(1, p.id());
            ps.setLong(2, p.chaineId());
            ps.setDate(3, java.sql.Date.valueOf(p.date()));
            ps.setInt(4, p.occurrence());
            ps.setString(5, p.statut().name());
            horodatage(ps, 6, d);
            horodatage(ps, 7, f);
            entier(ps, 8, parent);
            ps.setBoolean(9, "1".equals(c.get("enErreur")) || "true".equals(c.get("enErreur")));
            if (m == null) {
                ps.setNull(10, Types.VARCHAR);
            } else {
                ps.setString(10, m);
            }
            horodatage(ps, 11, p.prevueLe());
        });
    }

    // ---- runs ---------------------------------------------------------------------------------------------------

    private void insererRuns(List<EtatRunEtChamps> runs, boolean references) {
        if (runs.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(INSERT_RUN, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                EtatRun r = runs.get(i).run();
                Map<String, String> c = runs.get(i).champs();
                ps.setLong(1, r.id());
                ps.setLong(2, r.productionId());
                entier(ps, 3, references ? r.etapeId() : null);
                ps.setLong(4, r.jobId());
                horodatage(ps, 5, instant(c.get("prochainEssai")));
                horodatage(ps, 6, r.debut());
                horodatage(ps, 7, r.fin());
                ps.setString(8, r.statut().name());
                ps.setInt(9, r.tentative());
                entier(ps, 10, r.code() == null ? null : r.code().longValue());
                texte(ps, 11, c.get("sortie"), Integer.MAX_VALUE);
                texte(ps, 12, r.details(), Integer.MAX_VALUE);
                ps.setBoolean(13, "1".equals(c.get("force")) || "true".equals(c.get("force")));
                ps.setBoolean(14, r.sauteParOperateur());
                texte(ps, 15, c.get("lancementId"), 36);
                texte(ps, 16, r.instance(), 64);
                horodatage(ps, 17, finEnregistree(r, c));
                entier(ps, 18, nombre(c.get("retardMs")));
                entier(ps, 19, references ? nombre(c.get("agent")) : null);
                horodatage(ps, 20, instant(c.get("remisLe")));
                horodatage(ps, 21, instant(c.get("recuLe")));
                texte(ps, 22, r.motif(), 255);
            }

            @Override
            public int getBatchSize() {
                return runs.size();
            }
        });
    }

    private static Instant finEnregistree(EtatRun r, Map<String, String> c) {
        Instant f = instant(c.get("finEnregistree"));
        return f != null ? f : r.fin();
    }

    private static CumulRuns.LigneStat ligneStat(EtatProduction p, ProductionArchivable.RunArchivable a) {
        EtatRun r = a.run();
        Long agent = nombre(a.champs().get("agent"));
        return new CumulRuns.LigneStat(r.id(), r.statut().name(), r.tentative(), r.debut(), r.fin(),
                finEnregistree(r, a.champs()), nombre(a.champs().get("retardMs")), r.jobId(), agent == null ? 0 : agent,
                r.instance(), p.chaineId(), r.type().name());
    }

    // ---- conversions --------------------------------------------------------------------------------------------

    private static Instant instant(String s) {
        return s == null || s.isEmpty() ? null : Instant.parse(s);
    }

    private static Long nombre(String s) {
        return s == null || s.isEmpty() ? null : Long.valueOf(s);
    }

    private static void horodatage(PreparedStatement ps, int i, Instant t) throws SQLException {
        if (t == null) {
            ps.setNull(i, Types.TIMESTAMP);
        } else {
            // même convention que CumulRuns et le reste du moteur (Timestamp.from) : équivalente à Hibernate tant que la JVM est en UTC
            ps.setTimestamp(i, Timestamp.from(t));
        }
    }

    private static void entier(PreparedStatement ps, int i, Long v) throws SQLException {
        if (v == null) {
            ps.setNull(i, Types.BIGINT);
        } else {
            ps.setLong(i, v);
        }
    }

    private static void texte(PreparedStatement ps, int i, String v, int max) throws SQLException {
        if (v == null || v.isEmpty()) {
            ps.setNull(i, Types.VARCHAR);
        } else {
            ps.setString(i, v.length() > max ? v.substring(0, max) : v);
        }
    }
}
