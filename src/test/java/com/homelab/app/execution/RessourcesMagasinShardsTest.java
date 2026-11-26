package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.shard.MagasinShards;
import com.homelab.app.execution.shard.ShardRouter;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/** Contrat des ressources rejoué sur la façade à N = 2 (bases 15 et 14, VIDÉES avant chaque test). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class RessourcesMagasinShardsTest extends ContratRessourcesMagasin {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 95_000_000L);
    private static final AtomicLong COMPTEUR = new AtomicLong();

    private static RedisClient client;
    private static StatefulRedisConnection<String, String> cx15;
    private static StatefulRedisConnection<String, String> cx14;
    private static MagasinShards dernier;
    private int shardDuTest;

    @Override
    protected MagasinExecutions magasin() {
        String url = System.getProperty("test.redis.url");
        if (client == null) {
            client = RedisClient.create(url);
            cx15 = client.connect();
            cx14 = RedisClient.create(url.replaceAll("/\\d+$", "/14")).connect();
        }
        cx15.sync().flushdb();
        cx14.sync().flushdb();
        if (dernier != null) {
            dernier.fermer();
        }
        shardDuTest = (int) (COMPTEUR.incrementAndGet() % 2);
        dernier = new MagasinShards(ROUTEUR, List.of(new MagasinRedis(client, 0, 100),
                new MagasinRedis(RedisClient.create(url.replaceAll("/\\d+$", "/14")), 0, 100)), 0);
        return dernier;
    }

    private long idDuShard() {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shardDuTest || ROUTEUR.shardDeChaine(id) != shardDuTest);
        return id;
    }

    /** Identifiants porteurs du shard du test (alternance d'un test à l'autre : les deux shards sont exercés). */
    @Override
    protected Jeu jeu(MagasinExecutions m, int n) {
        long p = idDuShard();
        List<EtatRun> liste = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            liste.add(new EtatRun(idDuShard(), p, 10 + i, 20 + i, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null,
                    null, false, null));
        }
        m.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 3, null), liste);
        return new Jeu(p, liste.stream().map(EtatRun::id).toList());
    }
}
