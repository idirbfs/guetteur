package com.homelab.app.execution.shard;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Attendant;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.moteur.ConclusionSousChaines;
import com.homelab.app.execution.moteur.GardeRedis;
import com.homelab.app.execution.moteur.SourceConfiguration;
import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Routage de la façade sur deux bases du Redis d'essai (15 et 14, VIDÉES avant chaque test). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class ShardsRoutageTest {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final LocalDate JOUR = LocalDate.of(2026, 11, 23);
    private static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 70_000_000L);

    private static RedisClient client15;
    private static RedisClient client14;
    private static StatefulRedisConnection<String, String> cx15;
    private static StatefulRedisConnection<String, String> cx14;

    private MagasinRedis[] spies;
    private MagasinShards m;

    private static String url(int base) {
        return System.getProperty("test.redis.url").replaceAll("/\\d+$", "/" + base);
    }

    @BeforeEach
    void init() {
        if (client15 == null) {
            client15 = RedisClient.create(url(15));
            client14 = RedisClient.create(url(14));
            cx15 = client15.connect();
            cx14 = client14.connect();
        }
        cx15.sync().flushdb();
        cx14.sync().flushdb();
        spies = new MagasinRedis[]{spy(new MagasinRedis(client15, 0, 100)), spy(new MagasinRedis(client14, 0, 100))};
        m = new MagasinShards(ROUTEUR, List.of(spies), 0);
    }

    @AfterAll
    static void fermer() {
        for (StatefulRedisConnection<String, String> c : List.of(cx15, cx14)) {
            if (c != null) {
                c.close();
            }
        }
        if (client15 != null) {
            client15.shutdown();
            client14.shutdown();
            client15 = null;
        }
    }

    /** Identifiant dont le shard (production/run et chaîne) est {@code shard}. */
    private static long idSur(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard);
        return id;
    }

    /** Production (chaîne = production) sur {@code shard} avec {@code n} runs WAITING du type donné : {production, run1...}. */
    private long[] creer(int shard, JobType type, int n) {
        long p = idSur(shard);
        List<EtatRun> runs = new ArrayList<>();
        long[] ids = new long[n + 1];
        ids[0] = p;
        for (int i = 0; i < n; i++) {
            long r = idSur(shard);
            ids[i + 1] = r;
            runs.add(new EtatRun(r, p, 10 + i, 20 + i, type, RunStatus.WAITING, 0, null, null, null, null, null, false, null));
        }
        m.creerProduction(new EtatProduction(p, p, JOUR, 0, ProductionStatus.PENDING, 1, null), runs);
        return ids;
    }

    private void preparer(long[] ids) {
        for (int i = 1; i < ids.length; i++) {
            assertThat(m.preparer(ids[0], ids[i], i, T0)).isTrue();
        }
    }

    @Test
    void productionEtRunsAtterrissentSurLeShardDeLaChaine() {
        for (int shard = 0; shard < 2; shard++) {
            long[] ids = creer(shard, JobType.SHELL, 2);
            int autre = 1 - shard;
            assertThat(m.pourShard(shard).production(ids[0])).isPresent();
            assertThat(m.pourShard(autre).production(ids[0])).isEmpty();
            assertThat(m.pourShard(shard).runs(ids[0])).hasSize(2);
            assertThat(m.pourShard(autre).runs(ids[0])).isEmpty();
            assertThat(m.pourShard(shard).idProduction(ids[0], JOUR, 0)).hasValue(ids[0]);
            assertThat(m.pourShard(autre).idProduction(ids[0], JOUR, 0)).isEmpty();
            assertThat(m.production(ids[0])).isPresent();
            assertThat(m.chaineActive(ids[0])).isTrue();
        }
        assertThat(m.lireProductions(java.util.Set.of())).hasSize(2);
    }

    @Test
    void localiserRunInterrogeUnSeulShard() {
        for (int shard = 0; shard < 2; shard++) {
            long[] ids = creer(shard, JobType.SHELL, 1);
            preparer(ids);
            Prise x = m.prendre(JobType.SHELL, 10, 10, 0, "pod-a", T0).get(0);
            m.demarrerLot(List.of(x), T0);
            org.mockito.Mockito.clearInvocations(spies);
            assertThat(m.productionDuRun(ids[1])).hasValue(ids[0]);
            assertThat(m.localiserRun(ids[1])).hasValue(ids[0]);
            verify(spies[shard]).productionDuRun(ids[1]);
            verify(spies[shard]).localiserRun(ids[1]);
            verify(spies[1 - shard], never()).productionDuRun(anyLong());
            verify(spies[1 - shard], never()).localiserRun(anyLong());
        }
    }

    @Test
    void filleSurUnAutreShardConclutLeParent() {
        // parent RUNNING sur le shard 0 ; fille sur le shard 1, close puis purgée avant l'inscription de l'attendant
        long[] parent = creer(0, JobType.SUB_CHAIN, 1);
        preparer(parent);
        Prise prise = m.prendre(JobType.SUB_CHAIN, 10, 10, 0, "pod-a", T0).get(0);
        m.demarrerLot(List.of(prise), T0);
        assertThat(m.run(parent[0], parent[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        long fille = idSur(1);

        assertThat(m.attendreFille(fille, new Attendant(parent[0], parent[1], 1))).isTrue();
        assertThat(m.pourShard(1).attendants(fille)).hasSize(1);
        assertThat(m.pourShard(0).attendants(fille)).isEmpty();

        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-a");
        ClockService clock = new ClockService(Clock.fixed(T0, ZoneOffset.UTC), new SchedulerProperties());
        GardeRedis garde = new GardeRedis(m, lease, clock, new SimpleMeterRegistry(), mock(SourceConfiguration.class),
                new SchedulerMetrics(new SimpleMeterRegistry()));
        new ConclusionSousChaines(m, garde, id -> Optional.of(ProductionStatus.DONE_OK)).rejouer();

        assertThat(m.run(parent[0], parent[1]).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(m.attendants(fille)).isEmpty();
        assertThat(m.fillesAConclure(100)).doesNotContain(fille);
    }

    @Test
    void demarrerLotRegroupeParShard() {
        long[] a = creer(0, JobType.SHELL, 1);
        long[] b = creer(1, JobType.SHELL, 1);
        long[] c = creer(0, JobType.SHELL, 1);
        long[] d = creer(1, JobType.SHELL, 1);
        for (long[] ids : List.of(a, b, c, d)) {
            preparer(ids);
        }
        List<Prise> prises = m.prendre(JobType.SHELL, 10, 10, 0, "pod-a", T0);
        assertThat(prises).hasSize(4);
        Map<Long, Prise> parRun = new java.util.HashMap<>();
        prises.forEach(x -> parRun.put(x.runId(), x));
        // ordre entrelacé des shards, avec une prise au jeton invalide au milieu
        Prise perdue = new Prise(b[0], b[1], "jeton-invalide");
        List<Prise> lot = List.of(parRun.get(a[1]), perdue, parRun.get(d[1]), parRun.get(c[1]));
        org.mockito.Mockito.clearInvocations(spies);
        List<ResultatDemarrage> res = m.demarrerLot(lot, T0);
        assertThat(res).extracting(ResultatDemarrage::issue).containsExactly(ResultatDemarrage.Issue.DEMARRE,
                ResultatDemarrage.Issue.PERDU, ResultatDemarrage.Issue.DEMARRE, ResultatDemarrage.Issue.DEMARRE);
        verify(spies[0], org.mockito.Mockito.times(1)).demarrerLot(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
        verify(spies[1], org.mockito.Mockito.times(1)).demarrerLot(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
        assertThat(m.run(a[0], a[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(m.run(c[0], c[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(m.run(d[0], d[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(m.run(b[0], b[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void quotaK8sDiviseParShard() {
        for (int shard = 0; shard < 2; shard++) {
            for (int i = 0; i < 3; i++) {
                preparer(creer(shard, JobType.K8S_JOB, 1));
            }
        }
        // limite globale 4 sur 2 shards : 2 par shard, jamais 4 sur un seul
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 4, "pod-a", T0)).hasSize(4);
        assertThat(spies[0].k8sEnCours()).isEqualTo(2);
        assertThat(spies[1].k8sEnCours()).isEqualTo(2);
        assertThat(m.k8sEnCours()).isEqualTo(4);
        assertThat(m.prendre(JobType.K8S_JOB, 10, 10, 4, "pod-a", T0)).isEmpty();
        // limite impaire : arrondie au supérieur par shard (ceil(3 / 2) = 2)
        assertThat(m.enFile(JobType.K8S_JOB)).hasSize(2);
    }

    @Test
    void priseEquitableEntreShards() {
        preparer(creer(0, JobType.SHELL, 4));
        preparer(creer(1, JobType.SHELL, 4));
        List<Long> shards = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            for (Prise x : m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0)) {
                shards.add((long) ROUTEUR.shardDe(x.productionId()));
            }
        }
        assertThat(shards).hasSize(4).containsExactlyInAnyOrder(0L, 0L, 1L, 1L);
    }

    @Test
    void lireProductionsParChaineGroupeParShard() {
        long[] a = creer(0, JobType.SHELL, 1);
        long[] b = creer(1, JobType.SHELL, 1);
        // chaîne = production dans creer() : une chaîne par shard
        assertThat(m.lireProductions(java.util.Set.of(a[0])).stream().map(com.homelab.app.execution.ProductionLue::id)).containsExactly(a[0]);
        assertThat(m.lireProductions(java.util.Set.of(b[0])).stream().map(com.homelab.app.execution.ProductionLue::id)).containsExactly(b[0]);
        assertThat(m.lireProductions(java.util.Set.of(a[0], b[0])).stream().map(com.homelab.app.execution.ProductionLue::id))
                .containsExactlyInAnyOrder(a[0], b[0]).isSorted();
        assertThat(m.lireProductions(java.util.Set.of(idSur(0)))).isEmpty();
    }

    @Test
    void creationRefuseUneProductionOuUnRunSurLeMauvaisShard() {
        long p = idSur(0);
        long chaineAilleurs = idSur(1);
        assertThatThrownBy(() -> m.creerProduction(new EtatProduction(p, chaineAilleurs, JOUR, 0, ProductionStatus.PENDING, 1, null), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("chaîne");
        long runAilleurs = idSur(1);
        EtatRun r = new EtatRun(runAilleurs, p, 1, 1, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null);
        assertThatThrownBy(() -> m.creerProduction(new EtatProduction(p, p, JOUR, 0, ProductionStatus.PENDING, 1, null), List.of(r),
                Map.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Run");
        assertThat(m.production(p)).isEmpty();
    }

    @Test
    void acquittementDArchiveRouteVersLeShardProprietaire() {
        long[] a = creer(0, JobType.SHELL, 1);
        long[] b = creer(1, JobType.SHELL, 1);
        m.demanderArchivage(a[0]);
        m.demanderArchivage(b[0]);
        List<com.homelab.app.execution.DemandeArchivage> demandes = m.aArchiver("c1", 10, 60_000);
        assertThat(demandes).hasSize(2);
        for (var d : demandes) {
            int shard = ROUTEUR.shardDe(d.productionId());
            assertThat(d.id()).startsWith(shard + ":");
        }
        org.mockito.Mockito.clearInvocations(spies);
        var d1 = demandes.stream().filter(d -> ROUTEUR.shardDe(d.productionId()) == 1).findFirst().orElseThrow();
        m.acquitterArchivage(d1.id());
        String brut = d1.id().substring(2);
        verify(spies[1]).acquitterArchivage(brut);
        verify(spies[0], never()).acquitterArchivage(org.mockito.ArgumentMatchers.anyString());
        assertThatThrownBy(() -> m.acquitterArchivage("1700000000000-0")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sans shard");
        assertThatThrownBy(() -> m.acquitterArchivage("7:1-0")).isInstanceOf(IllegalArgumentException.class);
        // un consommateur par shard garde les identifiants bruts
        assertThat(m.pourShard(1).aArchiver("c2", 10, 0)).extracting(com.homelab.app.execution.DemandeArchivage::id)
                .noneMatch(id -> id.contains(":"));
    }

    @Test
    void dependantesEcritesSurLeShardDeLaChaineSource() {
        long source = idSur(1);
        long b = idSur(0);
        m.inscrireDependante(b, source, JOUR);
        assertThat(m.pourShard(1).dependantes(source, JOUR)).containsExactly(b);
        assertThat(m.pourShard(0).dependantes(source, JOUR)).isEmpty();
        m.retirerDependante(b, source, JOUR);
        assertThat(m.dependantes(source, JOUR)).isEmpty();
    }

    @Test
    void uneSeuleInstanceNUtiliseAucuneFacade() {
        SchedulerProperties p = new SchedulerProperties();
        p.getMoteur().setRedisHote("localhost");
        p.getMoteur().setRedisPort(redisPort());
        p.getMoteur().setRedisBase(15);
        new ApplicationContextRunner()
                .withUserConfiguration(ConfigurationShards.class, MagasinRedis.class)
                .withBean(SchedulerProperties.class, () -> p)
                .withPropertyValues("scheduler.moteur.mode=redis")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(MagasinExecutions.class)).hasSize(1);
                    assertThat(ctx.getBean(MagasinExecutions.class)).isExactlyInstanceOf(MagasinRedis.class);
                    assertThat(ctx).doesNotHaveBean(MagasinShards.class);
                    assertThat(ctx.getBean(MagasinExecutions.class).nombreDeShards()).isEqualTo(1);
                });
        // le Redis est marqué « 1 shard » : un démarrage à deux shards est refusé
        assertThat(cx15.sync().get("app0000:shards")).isEqualTo("1");
        SchedulerProperties deux = new SchedulerProperties();
        deux.getMoteur().setRedisHotes("localhost:" + redisPort() + "/15,localhost:" + redisPort() + "/14");
        new ApplicationContextRunner()
                .withUserConfiguration(ConfigurationShards.class, MagasinRedis.class)
                .withBean(SchedulerProperties.class, () -> deux)
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withPropertyValues("scheduler.moteur.mode=redis",
                        "scheduler.moteur.redis-hotes=" + deux.getMoteur().getRedisHotes())
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void plusieursInstancesUtilisentLaFacadeEtAcceptentLesAgents() {
        SchedulerProperties p = new SchedulerProperties();
        String hotes = "localhost:" + redisPort() + "/15,localhost:" + redisPort() + "/14";
        p.getMoteur().setRedisHotes(hotes);
        JdbcTemplate sansAgent = mock(JdbcTemplate.class);
        when(sansAgent.queryForObject("select count(*) from job where type = 'AGENT'", Integer.class)).thenReturn(0);
        new ApplicationContextRunner()
                .withUserConfiguration(ConfigurationShards.class, MagasinRedis.class)
                .withBean(SchedulerProperties.class, () -> p)
                .withBean(JdbcTemplate.class, () -> sansAgent)
                .withPropertyValues("scheduler.moteur.mode=redis", "scheduler.moteur.redis-hotes=" + hotes)
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBeansOfType(MagasinExecutions.class)).hasSize(1);
                    assertThat(ctx.getBean(MagasinExecutions.class)).isExactlyInstanceOf(MagasinShards.class);
                    assertThat(ctx.getBean(MagasinExecutions.class).nombreDeShards()).isEqualTo(2);
                    assertThat(ctx.getBean(MagasinAgents.class)).isSameAs(ctx.getBean(MagasinExecutions.class));
                });
        cx15.sync().flushdb();
        cx14.sync().flushdb();
        JdbcTemplate avecAgent = mock(JdbcTemplate.class);
        when(avecAgent.queryForObject("select count(*) from job where type = 'AGENT'", Integer.class)).thenReturn(3);
        new ApplicationContextRunner()
                .withUserConfiguration(ConfigurationShards.class, MagasinRedis.class)
                .withBean(SchedulerProperties.class, () -> p)
                .withBean(JdbcTemplate.class, () -> avecAgent)
                .withPropertyValues("scheduler.moteur.mode=redis", "scheduler.moteur.redis-hotes=" + hotes)
                .run(ctx -> {
                    // des jobs AGENT n'empêchent plus le démarrage (agents répartis par shard)
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(MagasinAgents.class)).isInstanceOf(MagasinShards.class);
                });
        cx15.sync().flushdb();
        cx14.sync().flushdb();
    }

    private static int redisPort() {
        return java.net.URI.create(System.getProperty("test.redis.url")).getPort();
    }
}
