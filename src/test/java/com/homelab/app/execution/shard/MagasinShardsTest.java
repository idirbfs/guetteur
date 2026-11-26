package com.homelab.app.execution.shard;

import com.homelab.app.execution.ContratMagasinExecutions;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Contrat du magasin rejoué sur la façade à N = 2 (bases 15 et 14 du Redis d'essai, VIDÉES avant chaque test).
 * Les identifiants du contrat sont arbitraires : pour qu'ils soient « porteurs du shard » comme en production, chaque
 * test n'en reçoit que de congrus à UN shard (chaîne comprise), en alternant les shards d'un test à l'autre. Le routage
 * entre les deux shards est couvert par {@link ShardsRoutageTest}. Les parties pas encore réparties (flux d'événements,
 * dépendantes) sont ignorées avec un renvoi à leur tâche.
 */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MagasinShardsTest extends ContratMagasinExecutions {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final AtomicLong COMPTEUR = new AtomicLong();
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 50_000_000L);

    private static RedisClient client;
    private static final StatefulRedisConnection<?, ?>[] connexions = new StatefulRedisConnection<?, ?>[2];
    private static MagasinShards dernier;
    private int shardDuTest;

    private static final Set<String> TACHE_5 = Set.of("transitionFaitePublieUnEvenement",
            "finDuFluxApresLeDernierEvenementEtLectureVide", "finDuFluxVideEstZero", "evenementDeTransitionSansContexteDansLeFlux",
            "preparerPasseEnPendingEtMetEnFile", "terminerPasseDoneOkEtPoseLesChamps");

    /** Quota K8S divisé par shard (ceil(limite / N)) : le contrat à un seul magasin suppose la limite entière sur un shard. */
    private static final Set<String> QUOTA_K8S = Set.of("limiteGlobaleK8sRespectee", "priseK8sReprisRendLeCompteur",
            "remettreEnFileRendLeCompteurK8sEtLaPlace", "terminerRendLaPlaceK8s");

    @BeforeEach
    void ignorerCeQuiAttendUneAutreTache(TestInfo info) {
        String nom = info.getTestMethod().map(m -> m.getName()).orElse("");
        Assumptions.assumeFalse(TACHE_5.contains(nom), "flux d'événements : curseurs par shard, tâche 5");
        Assumptions.assumeFalse(QUOTA_K8S.contains(nom), "quota K8S réparti par shard : couvert par ShardsRoutageTest.quotaK8sDiviseParShard");
    }

    private static boolean surLeShard(long id, int shard) {
        return ROUTEUR.shardDe(id) == shard && ROUTEUR.shardDeChaine(id) == shard;
    }

    /** La façade refuse le parcours (il se fait par shard). */
    @Override
    public void productionsActivesParcourtToutesLesProductionsParPages() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> magasin().productionsActives("0", 3))
                .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("par shard");
    }

    /** La façade refuse la réinscription groupée (elle se fait par shard). */
    @Override
    public void reinscrireAbsentesNeToucheQueLesActivesAbsentesDeLaFile() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> magasin().reinscrireAbsentes(java.util.List.of(1L), java.time.Instant.EPOCH))
                .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("par shard");
    }

    @Override
    protected long prochainId() {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (!surLeShard(id, shardDuTest));
        return id;
    }

    /** Identifiants des runs d'une production : même résidu que la production (pas = nombre de shards). */
    @Override
    protected int pasIds() {
        return ROUTEUR.shards();
    }

    @Override
    protected long prochainBloc() {
        IDS.addAndGet(10);
        return prochainId();
    }

    @Override
    protected MagasinExecutions magasin() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            String base = System.getProperty("test.redis.url");
            connexions[0] = client.connect();
            connexions[1] = RedisClient.create(base.replaceAll("/\\d+$", "/14")).connect();
        }
        connexions[0].sync().flushdb();
        connexions[1].sync().flushdb();
        if (dernier != null) {
            dernier.fermer();
        }
        shardDuTest = (int) (COMPTEUR.incrementAndGet() % 2);
        dernier = nouvelle(client, base14());
        return dernier;
    }

    private static String base14() {
        return System.getProperty("test.redis.url").replaceAll("/\\d+$", "/14");
    }

    private static MagasinShards nouvelle(RedisClient c15, String url14) {
        RedisClient c14 = RedisClient.create(url14);
        return new MagasinShards(ROUTEUR, List.of(new MagasinRedis(c15, 0, 100), new MagasinRedis(c14, 0, 100)), 0);
    }

    @Override
    protected void poserChamps(MagasinExecutions m, long productionId, Map<String, String> production,
                               Map<Long, Map<String, String>> runs) {
        var r = connexions[ROUTEUR.shardDe(productionId)].sync();
        @SuppressWarnings("unchecked")
        var sync = (io.lettuce.core.api.sync.RedisCommands<String, String>) r;
        if (!production.isEmpty()) {
            sync.hset("app0000:{p" + productionId + "}:prod", production);
        }
        runs.forEach((id, champs) -> sync.hset("app0000:{p" + productionId + "}:run:" + id, champs));
    }

    @AfterAll
    static void fermer() {
        if (dernier != null) {
            dernier.fermer();
            dernier = null;
        }
        for (int i = 0; i < 2; i++) {
            if (connexions[i] != null) {
                connexions[i].close();
                connexions[i] = null;
            }
        }
        if (client != null) {
            client.shutdown();
            client = null;
        }
    }
}
