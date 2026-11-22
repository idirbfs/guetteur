package com.homelab.app.scheduler.run;

import com.homelab.app.scheduler.SchedulerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.sql.DataSource;
import java.sql.Connection;

/**
 * Commit asynchrone LOCAL à une transaction du moteur (#160) : {@code SET LOCAL synchronous_commit = off}, PostgreSQL
 * seulement, si {@code scheduler.base.commit-asynchrone} est vrai (défaut : faux).
 * <p>
 * Effet : le {@code COMMIT} n'attend plus l'écriture du journal sur disque (la moitié de l'activité de PostgreSQL sous
 * charge, mesure #147). Risque : un crash de PostgreSQL (pas de l'application) peut perdre les dernières transactions
 * asynchrones validées (au plus ~3 × {@code wal_writer_delay}, 600 ms par défaut). Le journal étant séquentiel, une
 * transaction synchrone validée APRÈS elles les rend durables avec elle : seule la queue de transactions asynchrones
 * sans commit synchrone ultérieur peut disparaître.
 * <p>
 * N'appeler QUE dans une transaction dont la perte est sans effet externe et se rejoue d'elle-même :
 * <ul>
 *   <li>{@code WAITING -> PENDING} par lot : perdu = l'étape repasse WAITING et la passe suivante la reprend ;</li>
 *   <li>{@code production PENDING -> RUNNING} par lot : perdu = redémarrée à la passe suivante ;</li>
 *   <li>fins de runs {@code SIMULE} par lot : perdu = le run redevient RUNNING et son échéance est reconstatée.</li>
 * </ul>
 * JAMAIS pour {@code PENDING -> RUNNING} d'un job réel (le lancement suit le commit : une transition perdue relancerait
 * un job déjà exécuté), ni pour la fin d'un job réel, une remise d'agent, une action opérateur ou une écriture de l'API.
 */
@Component
public class CommitAsynchrone {

    private static final Logger log = LoggerFactory.getLogger(CommitAsynchrone.class);

    private final JdbcTemplate jdbc;
    private final boolean actif;

    public CommitAsynchrone(JdbcTemplate jdbc, DataSource dataSource, SchedulerProperties properties) {
        this.jdbc = jdbc;
        this.actif = properties.getBase().isCommitAsynchrone() && estPostgres(dataSource);
        if (properties.getBase().isCommitAsynchrone() && !actif) {
            log.info("scheduler.base.commit-asynchrone ignoré : la base n'est pas PostgreSQL");
        }
    }

    /** Vrai si le commit asynchrone local est appliqué (réglage actif et base PostgreSQL). */
    public boolean actif() {
        return actif;
    }

    /** Passe la transaction COURANTE en commit asynchrone (sans effet hors transaction ou si inactif). */
    public void appliquer() {
        if (actif && TransactionSynchronizationManager.isActualTransactionActive()) {
            jdbc.execute("SET LOCAL synchronous_commit = off");
        }
    }

    private static boolean estPostgres(DataSource dataSource) {
        try (Connection c = dataSource.getConnection()) {
            return "PostgreSQL".equalsIgnoreCase(c.getMetaData().getDatabaseProductName());
        } catch (Exception e) {
            return false;
        }
    }
}
