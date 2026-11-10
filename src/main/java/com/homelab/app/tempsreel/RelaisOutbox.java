package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.InetAddress;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Fan-out entre répliques par une table « outbox » ({@code realtime_event}, migration V12).
 *
 * <p><b>Écriture</b> ({@link #ecrire}) : appelée par le thread de diffusion, hors du chemin des transitions d'état,
 * une transaction par lot ; un échec est compté ({@code raison="outbox"}) et journalisé sans donnée, la diffusion
 * locale n'en dépend pas. <b>Lecture</b> ({@link #lire}) : périodique, seulement si cette réplique a des clients ;
 * les lignes de sa propre origine sont ignorées (déjà diffusées localement), les autres sont poussées à ses clients.
 *
 * <p><b>Déduplication</b> : le lecteur lit {@code id > filigrane - RECOUVREMENT} et retient les identifiants déjà
 * livrés. Un identifiant est attribué à l'insertion mais visible au commit : une ligne attribuée avant une autre et
 * commitée après lui serait sinon perdue (filigrane déjà dépassé). Le recouvrement la rattrape, l'ensemble des
 * identifiants vus l'empêche d'être livrée deux fois.
 */
@Component
class RelaisOutbox {

    private static final Logger log = LoggerFactory.getLogger(RelaisOutbox.class);

    /** Nombre d'identifiants relus sous le filigrane pour rattraper les commits tardifs. */
    static final int RECOUVREMENT = 128;
    private static final int LOT = 500;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final TempsReelProperties proprietes;
    private final ClockService clock;
    private final ConcentrateurSessions concentrateur;
    private final TempsReelMetrics metrics;
    private final String instance;

    /** Plus grand identifiant lu ; {@code null} tant que cette réplique n'a pas de client. */
    private Long filigrane;
    private final TreeSet<Long> vus = new TreeSet<>();

    @Autowired
    RelaisOutbox(JdbcTemplate jdbc, PlatformTransactionManager transactions, TempsReelProperties proprietes,
                 ClockService clock, ConcentrateurSessions concentrateur, TempsReelMetrics metrics) {
        this(jdbc, transactions, proprietes, clock, concentrateur, metrics, identifiantDInstance());
    }

    RelaisOutbox(JdbcTemplate jdbc, PlatformTransactionManager transactions, TempsReelProperties proprietes,
                 ClockService clock, ConcentrateurSessions concentrateur, TempsReelMetrics metrics, String instance) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactions);
        this.proprietes = proprietes;
        this.clock = clock;
        this.concentrateur = concentrateur;
        this.metrics = metrics;
        this.instance = instance;
    }

    private static String identifiantDInstance() {
        String hote;
        try {
            hote = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            hote = "node";
        }
        return hote + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    String instance() {
        return instance;
    }

    /** Écrit un lot d'événements complets pour les autres répliques. Ne lève jamais. */
    void ecrire(List<EvenementTempsReel> evenements) {
        if (!proprietes.isOutboxEnabled() || evenements.isEmpty()) {
            return;
        }
        try {
            transaction.executeWithoutResult(status -> jdbc.batchUpdate(
                    "INSERT INTO realtime_event (origin, type, chain_id, production_id, run_id, status,"
                            + " application_code, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    evenements, evenements.size(), (ps, e) -> {
                        ps.setString(1, instance);
                        ps.setString(2, e.type().name());
                        ps.setLong(3, e.chainId());
                        ps.setObject(4, e.productionId());
                        ps.setObject(5, e.runId());
                        ps.setString(6, e.statut());
                        ps.setString(7, e.codeApplication());
                        ps.setObject(8, OffsetDateTime.ofInstant(e.ts(), ZoneOffset.UTC));
                    }));
        } catch (RuntimeException e) {
            metrics.pertes(TempsReelMetrics.OUTBOX, evenements.size());
            log.warn("Écriture de l'outbox temps réel en échec ({})", e.getClass().getSimpleName());
        }
    }

    /**
     * Pose le filigrane sur la fin actuelle de l'outbox : le premier client d'une réplique ne reçoit pas l'ancien.
     * Les identifiants des dernières lignes sont marqués vus (le recouvrement ne les rejoue pas).
     */
    synchronized void initialiser() {
        if (filigrane != null || !proprietes.isOutboxEnabled()) {
            return;
        }
        try {
            Long max = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM realtime_event", Long.class);
            long fin = max == null ? 0 : max;
            vus.clear();
            vus.addAll(jdbc.queryForList("SELECT id FROM realtime_event WHERE id > ?", Long.class,
                    Math.max(0, fin - RECOUVREMENT)));
            filigrane = fin;
        } catch (RuntimeException e) {
            metrics.perte(TempsReelMetrics.OUTBOX);
            log.warn("Initialisation de la lecture de l'outbox temps réel en échec ({})", e.getClass().getSimpleName());
        }
    }

    /** Lit les lignes des autres répliques et les pousse aux clients locaux. Ne lève jamais. */
    synchronized void lire() {
        if (!proprietes.isOutboxEnabled()) {
            return;
        }
        if (concentrateur.nombre() == 0) {
            filigrane = null; // aucun client : aucune lecture ; la prochaine connexion repart de la fin
            vus.clear();
            return;
        }
        if (filigrane == null) {
            initialiser();
            if (filigrane == null) {
                return;
            }
        }
        try {
            List<Ligne> lignes;
            do {
                long bas = Math.max(0, filigrane - RECOUVREMENT);
                lignes = jdbc.query("SELECT id, origin, type, chain_id, production_id, run_id, status,"
                                + " application_code, created_at FROM realtime_event WHERE id > ? ORDER BY id LIMIT ?",
                        (rs, i) -> new Ligne(rs.getLong("id"), rs.getString("origin"),
                                new EvenementTempsReel(EvenementTempsReel.Type.valueOf(rs.getString("type")),
                                        rs.getLong("chain_id"), (Long) rs.getObject("production_id"),
                                        (Long) rs.getObject("run_id"), rs.getString("status"),
                                        rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                                        rs.getString("application_code"))),
                        bas, LOT);
                List<Ligne> nouvelles = new ArrayList<>();
                for (Ligne ligne : lignes) {
                    if (vus.add(ligne.id())) {
                        nouvelles.add(ligne);
                    }
                    filigrane = Math.max(filigrane, ligne.id());
                }
                for (Ligne ligne : nouvelles) {
                    if (!instance.equals(ligne.origine())) {
                        concentrateur.diffuser(ligne.evenement());
                    }
                }
                vus.headSet(filigrane - RECOUVREMENT, true).clear();
            } while (lignes.size() == LOT);
        } catch (RuntimeException e) {
            metrics.perte(TempsReelMetrics.OUTBOX);
            log.warn("Lecture de l'outbox temps réel en échec ({})", e.getClass().getSimpleName());
        }
    }

    /** Supprime les lignes plus vieilles que la durée de conservation ; renvoie leur nombre (0 en cas d'échec). */
    int purger() {
        try {
            return jdbc.update("DELETE FROM realtime_event WHERE created_at < ?",
                    OffsetDateTime.ofInstant(clock.now().minusMillis(proprietes.getOutboxRetentionMs()), ZoneOffset.UTC));
        } catch (RuntimeException e) {
            metrics.perte(TempsReelMetrics.OUTBOX);
            log.warn("Purge de l'outbox temps réel en échec ({})", e.getClass().getSimpleName());
            return 0;
        }
    }

    private record Ligne(long id, String origine, EvenementTempsReel evenement) {
    }
}
