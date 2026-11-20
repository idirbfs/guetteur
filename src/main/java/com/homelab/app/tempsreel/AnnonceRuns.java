package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Temps réel de la page Runs : chaque réplique observe toutes les {@code scheduler.realtime.runs-ms} (2 s ; 0 désactive)
 * le filigrane des cumuls et le nombre de runs PENDING et RUNNING et, si l'un a changé, diffuse {@code RUNS_UPDATED} à
 * SES clients seulement. Même modèle qu'{@link AnnonceInstances} : pas d'outbox (chaque réplique observe la même base),
 * rien n'est lu tant qu'aucun client n'est connecté.
 */
@Component
class AnnonceRuns {

    private static final Logger log = LoggerFactory.getLogger(AnnonceRuns.class);

    private final JdbcTemplate jdbc;
    private final ConcentrateurSessions concentrateur;
    private final ClockService horloge;
    private final long periodeMs;
    private ScheduledExecutorService planif;
    private volatile String derniere;

    @Autowired
    AnnonceRuns(JdbcTemplate jdbc, ConcentrateurSessions concentrateur, ClockService horloge,
                TempsReelProperties proprietes) {
        this(jdbc, concentrateur, horloge, proprietes.getRunsMs());
    }

    /** Période explicite (tests). */
    AnnonceRuns(JdbcTemplate jdbc, ConcentrateurSessions concentrateur, ClockService horloge, long periodeMs) {
        this.jdbc = jdbc;
        this.concentrateur = concentrateur;
        this.horloge = horloge;
        this.periodeMs = periodeMs;
    }

    @PostConstruct
    void demarrer() {
        if (periodeMs <= 0) {
            return;
        }
        planif = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "temps-reel-runs");
            t.setDaemon(true);
            return t;
        });
        planif.scheduleWithFixedDelay(this::observer, periodeMs, periodeMs, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (planif != null) {
            planif.shutdownNow();
        }
    }

    /** Une observation : diffuse si l'empreinte a changé depuis la précédente. Ne lève jamais. */
    void observer() {
        try {
            if (concentrateur.nombre() == 0) {
                derniere = null; // le prochain client reçoit le premier changement observé
                return;
            }
            String empreinte = empreinte();
            if (empreinte.equals(derniere)) {
                return;
            }
            boolean premiere = derniere == null;
            derniere = empreinte;
            if (!premiere) {
                concentrateur.diffuser(EvenementTempsReel.runs().avecTs(horloge.now()));
            }
        } catch (RuntimeException e) {
            log.debug("Observation des runs en échec ({})", e.getClass().getSimpleName());
        }
    }

    /** Dernière empreinte observée (nulle tant qu'aucun client n'est connecté) ; pour les tests. */
    String empreinteMemorisee() {
        return derniere;
    }

    /** Filigrane des fins (valeur et dernier id) et nombres de runs PENDING et RUNNING. */
    String empreinte() {
        String filigrane = jdbc.query("select valeur, dernier_id from run_stat_filigrane where mesure = 'fins'",
                (rs, i) -> rs.getTimestamp(1).getTime() + "/" + rs.getLong(2)).stream().findFirst().orElse("-");
        Long attente = jdbc.queryForObject("select count(*) from run where status = 'PENDING'", Long.class);
        Long enCours = jdbc.queryForObject("select count(*) from run where status = 'RUNNING'", Long.class);
        return filigrane + ";" + attente + ";" + enCours;
    }
}
