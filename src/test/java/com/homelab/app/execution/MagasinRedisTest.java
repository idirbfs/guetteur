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

    @Override
    protected void poserChamps(MagasinExecutions m, long productionId, Map<String, String> production,
                               Map<Long, Map<String, String>> runs) {
        if (!production.isEmpty()) {
            connexionTest.sync().hset("app0000:{p" + productionId + "}:prod", production);
        }
        runs.forEach((id, champs) -> connexionTest.sync().hset("app0000:{p" + productionId + "}:run:" + id, champs));
    }

    /** Après la purge : aucune clé de la production, unique et dernière occurrence avec une expiration, sans fuite d'index. */
    @Test
    void purgeLaisseSeulementLesClesAExpiration() {
        MagasinExecutions m = magasin();
        long chaine = 9_100_000_000L + System.nanoTime() % 1_000_000;
        long p = chaine + 1;
        LocalDate jour = LocalDate.of(2026, 11, 23);
        m.creerProduction(new EtatProduction(p, chaine, jour, 0, ProductionStatus.DONE_OK, 1, null),
                List.of(new EtatRun(p + 1, p, 1, 1, JobType.SHELL, RunStatus.DONE_OK, 1, null, null, null, null, null, false, null)));
        assertThat(m.purger(p, 3600)).isTrue();
        var r = connexionTest.sync();
        assertThat(r.keys("app0000:{p" + p + "}:*")).isEmpty();
        assertThat(r.ttl("app0000:unique:" + chaine + ":" + jour + ":0")).isBetween(1L, 3600L);
        assertThat(r.ttl("app0000:derniere:" + chaine + ":" + jour)).isBetween(1L, 3600L);
        assertThat(r.zscore("app0000:actives", String.valueOf(p))).isNull();
        assertThat(r.smembers("app0000:chaine:" + chaine + ":productions")).isEmpty();
        assertThat(r.smembers("app0000:chaine:" + chaine + ":actives")).isEmpty();
        assertThat(r.zscore("app0000:aEvaluer", String.valueOf(p))).isNull();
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
