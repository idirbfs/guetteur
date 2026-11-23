package com.homelab.app.execution;

import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Contrat des ressources sur un vrai Redis, ignoré sans {@code -Dtest.redis.url=redis://hote:6379/15} (la base visée est VIDÉE). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class RessourcesMagasinRedisTest extends ContratRessourcesMagasin {

    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;
    private static MagasinRedis dernier;

    @Override
    protected MagasinExecutions magasin() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            connexionTest = client.connect();
        }
        connexionTest.sync().flushdb();
        if (dernier != null) {
            dernier.fermer();
        }
        dernier = new MagasinRedis(client, 0, 100);
        return dernier;
    }
}
