package com.homelab.app.execution.shard;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinAgents.Remise;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agents répartis sur deux shards (bases 15 et 14, VIDÉES avant chaque test) : un agent reçoit les runs des DEUX shards,
 * la fin d'un run est appliquée sur le shard du run, un agent hors ligne ne fait rien perdre (spec §5.7).
 */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class AgentsShardsTest {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 70_000_000L);

    private static RedisClient c15;
    private static RedisClient c14;
    private static StatefulRedisConnection<String, String> cx15;
    private static StatefulRedisConnection<String, String> cx14;
    private MagasinShards facade;

    @BeforeEach
    void init() {
        if (c15 == null) {
            String base = System.getProperty("test.redis.url");
            c15 = RedisClient.create(base);
            c14 = RedisClient.create(base.replaceAll("/\\d+$", "/14"));
            cx15 = c15.connect();
            cx14 = c14.connect();
        }
        cx15.sync().flushdb();
        cx14.sync().flushdb();
        if (facade != null) {
            facade.fermer();
        }
        facade = new MagasinShards(ROUTEUR, List.of(new MagasinRedis(c15, 0, 100), new MagasinRedis(c14, 0, 100)), 0);
    }

    @AfterAll
    static void fermer() {
        if (cx15 != null) cx15.close();
        if (cx14 != null) cx14.close();
        if (c15 != null) c15.shutdown();
        if (c14 != null) c14.shutdown();
        c15 = null;
        c14 = null;
    }

    private MagasinAgents agents() {
        return (MagasinAgents) facade;
    }

    private MagasinAgents agentsDuShard(int i) {
        return (MagasinAgents) facade.pourShard(i);
    }

    private static long idSurShard(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard);
        return id;
    }

    /** Production d'un run AGENT prêt pour l'agent, sur le shard demandé ; renvoie [production, run]. */
    private long[] runPret(int shard, long agent, long score) {
        long p = idSurShard(shard);
        long r = idSurShard(shard);
        facade.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, 10, 20, JobType.AGENT, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        assertThat(agents().preparerPourAgent(p, r, score, agent, T)).isTrue();
        return new long[]{p, r};
    }

    @Test
    void agentRecoitDesRunsDesDeuxShards() {
        long agent = IDS.incrementAndGet();
        long[] a = runPret(0, agent, 1);
        long[] b = runPret(1, agent, 2);
        assertThat(agentsDuShard(0).enAttenteDeLAgent(agent)).isEqualTo(1);
        assertThat(agentsDuShard(1).enAttenteDeLAgent(agent)).isEqualTo(1);
        assertThat(agents().enAttenteDeLAgent(agent)).isEqualTo(2);
        assertThat(agents().pretsPourAgent(agent, 10)).containsExactlyInAnyOrder(new RefRun(a[0], a[1]), new RefRun(b[0], b[1]));
        assertThat(agents().pretsPourAgent(agent, 1)).hasSize(1);
        List<RefRun> pris = agents().remettreAgentLot(agent, 5,
                List.of(new Remise(a[0], a[1], UUID.randomUUID().toString()), new Remise(b[0], b[1], UUID.randomUUID().toString())), T);
        assertThat(pris).containsExactly(new RefRun(a[0], a[1]), new RefRun(b[0], b[1])); // ordre des demandes
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(2);
        assertThat(agents().pretsPourAgent(agent, 10)).isEmpty();
    }

    @Test
    void runsMaxEstGlobalSurLesDeuxShards() {
        long agent = IDS.incrementAndGet();
        long[] a = runPret(0, agent, 1);
        long[] b = runPret(1, agent, 2);
        List<RefRun> pris = agents().remettreAgentLot(agent, 1,
                List.of(new Remise(a[0], a[1], UUID.randomUUID().toString()), new Remise(b[0], b[1], UUID.randomUUID().toString())), T);
        assertThat(pris).hasSize(1);
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(1);
        assertThat(agents().pretsPourAgent(agent, 10)).hasSize(1);
    }

    @Test
    void finDeRunAgentSurLeBonShard() {
        long agent = IDS.incrementAndGet();
        long[] a = runPret(0, agent, 1);
        long[] b = runPret(1, agent, 2);
        agents().remettreAgentLot(agent, 5,
                List.of(new Remise(a[0], a[1], UUID.randomUUID().toString()), new Remise(b[0], b[1], UUID.randomUUID().toString())), T);
        assertThat(agentsDuShard(0).enCoursDeLAgent(agent)).isEqualTo(1);
        assertThat(agentsDuShard(1).enCoursDeLAgent(agent)).isEqualTo(1);
        facade.terminer(b[0], b[1], 1, RunStatus.DONE_OK, 0, "ok", T);
        assertThat(agentsDuShard(1).enCoursDeLAgent(agent)).isZero();
        assertThat(agentsDuShard(0).enCoursDeLAgent(agent)).isEqualTo(1);
        assertThat(agents().enCoursDeLAgent(agent)).isEqualTo(1);
        assertThat(facade.run(b[0], b[1]).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(facade.run(a[0], a[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(agents().lancement(b[0], b[1])).isPresent();
    }

    @Test
    void agentHorsLigneNeFaitRienPerdre() {
        long agent = IDS.incrementAndGet();
        long[] a = runPret(0, agent, 1);
        long[] b = runPret(1, agent, 2);
        // agent hors ligne : aucune remise, plusieurs lectures et un redémarrage de la façade ne perdent rien
        for (int i = 0; i < 3; i++) {
            assertThat(agents().pretsPourAgent(agent, 10)).hasSize(2);
        }
        facade.fermer();
        facade = new MagasinShards(ROUTEUR, List.of(new MagasinRedis(c15, 0, 100), new MagasinRedis(c14, 0, 100)), 0);
        assertThat(agents().enAttenteDeLAgent(agent)).isEqualTo(2);
        assertThat(facade.run(a[0], a[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        assertThat(facade.run(b[0], b[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        // l'agent revient : il reçoit les deux
        assertThat(agents().remettreAgentLot(agent, 5,
                List.of(new Remise(a[0], a[1], UUID.randomUUID().toString()), new Remise(b[0], b[1], UUID.randomUUID().toString())), T))
                .hasSize(2);
        assertThat(agents().enAttenteDeLAgent(agent)).isZero();
    }

    @Test
    void lancementRetrouveSurLeBonShard() {
        long agent = IDS.incrementAndGet();
        long[] a = runPret(0, agent, 1);
        long[] b = runPret(1, agent, 2);
        Remise ra = new Remise(a[0], a[1], UUID.randomUUID().toString());
        Remise rb = new Remise(b[0], b[1], UUID.randomUUID().toString());
        agents().remettreAgentLot(agent, 5, List.of(ra, rb), T);
        assertThat(agents().runDuLancement(ra.lancementId())).contains(new RefRun(a[0], a[1]));
        assertThat(agents().runDuLancement(rb.lancementId())).contains(new RefRun(b[0], b[1]));
        assertThat(agents().runDuLancement(UUID.randomUUID().toString())).isEmpty();
        assertThat(agents().marquerRecu(agent, rb.lancementId(), T.plusSeconds(1))).isTrue();
        assertThat(agents().marquerRecu(agent, rb.lancementId(), T.plusSeconds(2))).isFalse();
        assertThat(agents().demarrageAgent(ra.lancementId(), T.plusSeconds(2), "pid:1")).isTrue();
        assertThat(agents().demarrageAgent(UUID.randomUUID().toString(), T, null)).isFalse();
        Instant avant = T.plusSeconds(60);
        assertThat(agents().remisSansRecu(agent, avant)).containsExactly(new RefRun(a[0], a[1]));
        assertThat(agents().marquerRenvoi(ra.lancementId(), avant, avant)).isTrue();
        assertThat(agents().marquerRenvoi(ra.lancementId(), avant, avant)).isFalse();
        assertThat(agents().lancement(b[0], b[1]).orElseThrow().recuLe()).isEqualTo(T.plusSeconds(1));
    }
}
