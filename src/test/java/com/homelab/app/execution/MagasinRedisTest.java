package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Contrat sur un vrai Redis, ignoré sans {@code -Dtest.redis.url=redis://hote:6379/15} (la base visée est VIDÉE). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MagasinRedisTest extends ContratMagasinExecutions {

    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;
    private static MagasinRedis dernier;

    @Override
    protected MagasinExecutions magasin() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            connexionTest = client.connect();
        }
        connexionTest.sync().flushdb(); // chaque test part d'une base vide : les files de prêts sont globales
        if (dernier != null) {
            dernier.fermer();
        }
        dernier = new MagasinRedis(client, 0, 100);
        return dernier;
    }

    /** Champs facultatifs du flux (chaine, env) et événement de production (run absent) lus par le magasin. */
    @Test
    void evenementAvecContexteEtEvenementDeProductionSontLus() {
        MagasinExecutions m = magasin();
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "run", "9", "statut", "RUNNING",
                "chaine", "42", "env", "PROD"));
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "statut", "DONE_OK", "chaine", "42"));
        List<Evenement> lus = m.evenements("0", 10);
        assertThat(lus).hasSize(2);
        assertThat(lus.get(0)).extracting(Evenement::runId, Evenement::statut, Evenement::chaineId, Evenement::environnement)
                .containsExactly(9L, RunStatus.RUNNING, 42L, "PROD");
        assertThat(lus.get(1)).extracting(Evenement::runId, Evenement::statut, Evenement::chaineId, Evenement::environnement)
                .containsExactly(0L, RunStatus.DONE_OK, 42L, null);
        assertThat(m.finDuFlux()).isEqualTo(lus.get(1).id());
    }

    /** Une entrée illisible du flux est ignorée sans bloquer les suivantes. */
    @Test
    void entreeIllisibleDuFluxIgnoree() {
        MagasinExecutions m = magasin();
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "statut", "INCONNU"));
        connexionTest.sync().xadd("app0000:evenements", Map.of("statut", "RUNNING"));
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "run", "9", "statut", "RUNNING"));
        assertThat(m.evenements("0", 10)).extracting(Evenement::runId).containsExactly(9L);
    }

    /** Aucune réplique n'acquitte (Redis d'essai seul) : WAIT 1 échoue, le run revient PENDING dans sa file. */
    @Test
    void waitSansReplicaEstNonAcquitte() {
        magasin();
        verifierNonAcquittement(new MagasinRedis(client, 1, 100));
    }

    /** Sans exigence de réplicas, le démarrage est acquitté. */
    @Test
    void waitSansExigenceEstAcquitte() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
    }

    /** Après SCRIPT FLUSH, l'EVALSHA échoue en NOSCRIPT : le magasin recharge le script et réussit. */
    @Test
    void scriptsRechargesApresScriptFlush() {
        MagasinExecutions m = magasin();
        long id = 9_000_000_000L + System.nanoTime() % 1_000_000;
        m.creerProduction(new EtatProduction(id, id, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1,
                Instant.parse("2026-11-23T10:00:00Z")),
                List.of(new EtatRun(id + 1, id, 1, 1, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        assertThat(m.transition(id, id + 1, RunStatus.WAITING, RunStatus.PENDING, Map.of())).isEqualTo(ResultatTransition.FAITE);
        connexionTest.sync().scriptFlush();
        assertThat(m.transition(id, id + 1, RunStatus.PENDING, RunStatus.RUNNING, Map.of())).isEqualTo(ResultatTransition.FAITE);
        long id2 = id + 10;
        connexionTest.sync().scriptFlush();
        assertThat(m.creerProduction(new EtatProduction(id2, id2, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1,
                Instant.parse("2026-11-23T10:00:00Z")), List.of())).isEqualTo(id2);
    }

    @AfterAll
    static void fermer() {
        if (dernier != null) {
            dernier.fermer();
            dernier = null;
        }
        if (connexionTest != null) {
            connexionTest.close();
            connexionTest = null;
        }
        if (client != null) {
            client.shutdown();
            client = null;
        }
    }
}
