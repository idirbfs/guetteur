package com.homelab.app.execution.archive;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Mêmes scénarios que {@link ArchiveurTest} sur un vrai Redis ({@code -Dtest.redis.url=redis://hote:6379/14}, base VIDÉE). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class ArchiveurRedisTest extends ArchiveurTest {

    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;
    private static MagasinRedis dernier;

    @Override
    protected MagasinExecutions nouveauMagasin() {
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

    @Override
    protected void poserStatut(long productionId, ProductionStatus statut) {
        connexionTest.sync().hset("app0000:{p" + productionId + "}:prod", "statut", statut.name());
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
