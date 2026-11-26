package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.execution.shard.MagasinShards;
import com.homelab.app.execution.shard.ShardRouter;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Un shard (ou le coordinateur) en panne n'arrête jamais les shards sains (bases 15 et 14, VIDÉES). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class ShardEnPanneTest {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 95_000_000L);

    private RedisClient c15;
    private RedisClient c14;
    private StatefulRedisConnection<String, String> x15;
    private StatefulRedisConnection<String, String> x14;
    private MagasinRedis[] spies;
    private MagasinShards m;

    private static long idSur(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard);
        return id;
    }

    @BeforeEach
    void init() {
        String url = System.getProperty("test.redis.url");
        c15 = RedisClient.create(url);
        c14 = RedisClient.create(url.replaceAll("/\\d+$", "/14"));
        x15 = c15.connect();
        x14 = c14.connect();
        x15.sync().flushdb();
        x14.sync().flushdb();
        spies = new MagasinRedis[]{spy(new MagasinRedis(c15, 0, 100)), spy(new MagasinRedis(c14, 0, 100))};
        m = new MagasinShards(ROUTEUR, List.of(spies), 0);
    }

    @AfterEach
    void fermer() {
        m.fermer();
        x15.close();
        x14.close();
        c15.shutdown();
        c14.shutdown();
    }

    @Test
    void battementEcritSurLesShardsSainsEnCasDeShardEnPanne() {
        doThrow(new RuntimeException("shard 0 en panne")).when(spies[0]).battreInstance(any(), anyInt(), any());
        MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
        assertThatThrownBy(() -> m.battreInstance("pod-a", 30, horloge.maintenant)).isInstanceOf(RuntimeException.class);
        verify(spies[1]).battreInstance(any(), anyInt(), any());
        assertThat(spies[1].instanceVivante("pod-a", horloge.maintenant)).isTrue();
    }

    @Test
    void unShardEnPanneNArretePasLEntretienDesAutres() {
        SchedulerProperties props = new SchedulerProperties();
        MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
        ClockService clock = new ClockService(horloge, props);
        MoteurRedisTest.Source source = new MoteurRedisTest.Source();
        SchedulerMetrics metrics = new SchedulerMetrics(new SimpleMeterRegistry());
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-a");
        GardeRedis garde = new GardeRedis(m, lease, clock, new SimpleMeterRegistry(), source, metrics);
        EntretienMoteur entretien = new EntretienMoteur(m, source, List.of(), garde, clock, props, new SimpleMeterRegistry(), "pod-a");
        doThrow(new RuntimeException("shard 1 en panne")).when(spies[1]).battreInstance(any(), anyInt(), any());

        assertThatCode(() -> entretien.entretenir(0)).doesNotThrowAnyException();
        verify(spies[0]).battreInstance(any(), anyInt(), any());
    }

    @Test
    void coordinateurEnPanneNArretePasLaPriseDesAutresShards() {
        SchedulerProperties props = new SchedulerProperties();
        MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
        ClockService clock = new ClockService(horloge, props);
        MoteurRedisTest.Source source = new MoteurRedisTest.Source();
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        MoteurRedis moteur = new MoteurRedis(m, source, List.of(exec), mock(MetriquesSla.class),
                new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
        long p = idSur(1);
        long r = idSur(1);
        m.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        assertThat(m.preparer(p, r, 1, clock.now())).isTrue();
        doThrow(new RuntimeException("coordinateur en panne")).when(spies[0]).versionLiberations();

        assertThatCode(() -> moteur.cycleSansEvaluation(1)).doesNotThrowAnyException();
        assertThat(exec.lances).contains(r);
    }
}
