package com.homelab.app.execution;

import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Contrat des runs d'agents sur un vrai Redis, ignoré sans {@code -Dtest.redis.url=redis://hote:6379/7} (la base visée est VIDÉE). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MagasinRedisAgentsTest extends ContratMagasinAgents {

    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;
    private static MagasinRedis dernier;

    @Override
    protected MagasinAgents creer() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            connexionTest = client.connect();
        }
        connexionTest.sync().flushdb(); // chaque test part d'une base vide : les files d'agents sont globales
        if (dernier != null) {
            dernier.fermer();
        }
        dernier = new MagasinRedis(client, 0, 100);
        return dernier;
    }

    /** Aucune réplique n'acquitte (Redis d'essai seul) : WAIT 1 échoue, tout le lot revient PENDING dans la file de l'agent. */
    @Test
    void waitSansReplicaEstNonAcquitte() {
        verifierNonAcquittementAgent(new MagasinRedis(client, 1, 100));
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
