package com.homelab.app.execution;

import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Contrat sur un vrai Redis, ignoré sans {@code -Dtest.redis.url=redis://hote:6379/15} (la base visée est VIDÉE). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MagasinRedisTest extends ContratMagasinExecutions {

    private static RedisClient client;

    @Override
    protected MagasinExecutions magasin() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            client.connect().sync().flushdb();
        }
        return new MagasinRedis(client);
    }

    @AfterAll
    static void fermer() {
        if (client != null) {
            client.shutdown();
            client = null;
        }
    }
}
