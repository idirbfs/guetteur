package com.homelab.app.execution.shard;

import com.homelab.app.execution.ContratMagasinAgents;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;

/**
 * Contrat des runs d'agents rejoué sur la façade à N = 2 (bases 15 et 14, vidées avant chaque test). Les identifiants du
 * contrat se suivent : les productions alternent donc naturellement entre les deux shards.
 */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MagasinShardsAgentsTest extends ContratMagasinAgents {

    private static RedisClient c15;
    private static RedisClient c14;
    private static StatefulRedisConnection<String, String> cx15;
    private static StatefulRedisConnection<String, String> cx14;
    private static MagasinShards dernier;
    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final java.util.concurrent.atomic.AtomicLong BASE =
            new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis() % 1_000_000 * 1000 + 90_000_000L);
    private static final java.util.concurrent.atomic.AtomicLong ALTERNANCE = new java.util.concurrent.atomic.AtomicLong();

    /** Les productions alternent entre les deux shards ; la chaîne (même identifiant) est sur le même shard. */
    @Override
    protected long nouvelleProduction(int n) {
        int shard = (int) (ALTERNANCE.incrementAndGet() % 2);
        long id = BASE.addAndGet(100);
        while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard) {
            id++;
        }
        return id;
    }

    @Override
    protected boolean fluxDisponible() {
        return false; // flux d'événements : curseurs par shard, couverts par les tests de la tâche 5
    }

    @Override
    protected int pasIds() {
        return 2;
    }

    private static void ouvrir() {
        if (c15 == null) {
            String base = System.getProperty("test.redis.url");
            c15 = RedisClient.create(base);
            c14 = RedisClient.create(base.replaceAll("/\\d+$", "/14"));
            cx15 = c15.connect();
            cx14 = c14.connect();
        }
        cx15.sync().flushdb();
        cx14.sync().flushdb();
        if (dernier != null) {
            dernier.fermer();
            dernier = null;
        }
    }

    private static MagasinShards facade(int waitReplicas) {
        return new MagasinShards(new ShardRouter(2),
                List.of(new MagasinRedis(c15, waitReplicas, 100), new MagasinRedis(c14, waitReplicas, 100)), 0);
    }

    @Override
    protected MagasinAgents creer() {
        ouvrir();
        dernier = facade(0);
        return (MagasinAgents) dernier;
    }

    /** Aucune réplique n'acquitte : tout lot revient PENDING dans la file de l'agent, sur chaque shard. */
    @Test
    void waitSansReplicaEstNonAcquitte() {
        ouvrir();
        dernier = facade(1);
        verifierNonAcquittementAgent((MagasinAgents) dernier);
    }

    @AfterAll
    static void fermer() {
        if (dernier != null) {
            dernier.fermer();
            dernier = null;
        }
        if (cx15 != null) cx15.close();
        if (cx14 != null) cx14.close();
        if (c15 != null) c15.shutdown();
        if (c14 != null) c14.shutdown();
        c15 = null;
        c14 = null;
    }
}
