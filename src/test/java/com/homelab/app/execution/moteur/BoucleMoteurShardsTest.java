package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.execution.memoire.MagasinMemoireShards;
import com.homelab.app.execution.shard.ShardRouter;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Boucles du moteur par shard : une famille de fils par shard, chacune sur les files de son shard. */
class BoucleMoteurShardsTest {

    private static final AtomicLong IDS = new AtomicLong(2_000_000_000_000L);

    MoteurRedisTest.Horloge horloge;
    ClockService clock;
    SchedulerProperties props;
    SchedulerMetrics metrics;
    SimpleMeterRegistry registre;
    MoteurRedisTest.Source source;

    @BeforeEach
    void init() {
        horloge = new MoteurRedisTest.Horloge();
        props = new SchedulerProperties();
        props.getMoteur().setPriseBoucles(2);
        clock = new ClockService(horloge, props);
        registre = new SimpleMeterRegistry();
        metrics = new SchedulerMetrics(registre);
        source = new MoteurRedisTest.Source();
    }

    private EntretienMoteur entretien(MagasinExecutions magasin, MagasinExecutions pourGarde, String instance) {
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn(instance);
        GardeRedis garde = new GardeRedis(pourGarde, lease, clock, registre, source, metrics);
        return new EntretienMoteur(magasin, source, List.of(new MoteurRedisTest.Executeur(JobType.SHELL)), garde, clock, props,
                registre, instance);
    }

    private MoteurRedis moteur(MagasinExecutions magasin, EntretienMoteur entretien) {
        return new MoteurRedis(magasin, source, List.of(new MoteurRedisTest.Executeur(JobType.SHELL)), mock(MetriquesSla.class),
                metrics, props, clock, "pod-a", entretien);
    }

    @Test
    void uneBoucleDePriseParShard() throws Exception {
        Map<Integer, Set<String>> fils = new ConcurrentHashMap<>();
        MagasinMemoire[] spies = new MagasinMemoire[2];
        for (int i = 0; i < 2; i++) {
            final int shard = i;
            spies[i] = Mockito.spy(new MagasinMemoire());
            Mockito.doAnswer(inv -> {
                fils.computeIfAbsent(shard, k -> ConcurrentHashMap.newKeySet()).add(Thread.currentThread().getName());
                return inv.callRealMethod();
            }).when(spies[i]).prendre(any(), anyInt(), anyInt(), anyInt(), any(), any());
        }
        MagasinExecutions facade = MagasinMemoireShards.creer(spies);
        BoucleMoteur boucle = new BoucleMoteur(moteur(facade, entretien(facade, spies[0], "pod-a")), props,
                entretien(facade, spies[0], "pod-a"));
        boucle.demarrer();
        try {
            Thread.sleep(400);
        } finally {
            boucle.arreter();
        }
        // deux boucles de prise (principale + 1 supplémentaire) et une évaluation par shard
        assertThat(boucle.nomsDesFils()).containsExactlyInAnyOrder(
                "moteur-redis-0-prise-0", "moteur-redis-0-evaluation", "moteur-redis-0-prise-1",
                "moteur-redis-1-prise-0", "moteur-redis-1-evaluation", "moteur-redis-1-prise-1");
        assertThat(fils.get(0)).isNotEmpty().allMatch(n -> n.startsWith("moteur-redis-0-prise-"));
        assertThat(fils.get(1)).isNotEmpty().allMatch(n -> n.startsWith("moteur-redis-1-prise-"));
        assertThat(fils.get(0)).contains("moteur-redis-0-prise-0", "moteur-redis-0-prise-1");
        assertThat(fils.get(1)).contains("moteur-redis-1-prise-0", "moteur-redis-1-prise-1");
        // tous les fils sont arrêtés
        assertThat(Thread.getAllStackTraces().keySet()).noneMatch(t -> t.isAlive() && t.getName().startsWith("moteur-redis-0-")
                || t.isAlive() && t.getName().startsWith("moteur-redis-1-"));
    }

    @Test
    void unSeulShardGardeLesNomsDeFilsDAvant() throws Exception {
        MagasinMemoire magasin = new MagasinMemoire();
        EntretienMoteur entretien = entretien(magasin, magasin, "pod-a");
        BoucleMoteur boucle = new BoucleMoteur(moteur(magasin, entretien), props, entretien);
        boucle.demarrer();
        try {
            assertThat(boucle.nomsDesFils()).containsExactlyInAnyOrder("moteur-redis", "moteur-redis-evaluation",
                    "moteur-redis-prise-1");
        } finally {
            boucle.arreter();
        }
    }

    private static final ShardRouter ROUTEUR = new ShardRouter(2);

    /** Prochain identifiant dont le shard (ShardRouter.shardDe) est {@code shard}. */
    private static long idDuShard(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard);
        return id;
    }

    /** Run RUNNING démarré par {@code instance} sur le magasin d'un shard. */
    private EtatRun demarre(MagasinMemoire shard, int numero, String instance) {
        long p = idDuShard(numero);
        long r = idDuShard(numero);
        shard.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        shard.evaluee(p);
        shard.preparer(p, r, 1, clock.now());
        Prise prise = shard.prendre(JobType.SHELL, 100, 100, 0, instance, clock.now()).stream()
                .filter(x -> x.runId() == r).findFirst().orElseThrow();
        assertThat(shard.demarrer(p, r, prise.jeton(), clock.now()).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        return shard.run(p, r).orElseThrow();
    }

    @Test
    void entretienParShardAvecSonVerrou() {
        MagasinMemoire s0 = new MagasinMemoire();
        MagasinMemoire s1 = new MagasinMemoire();
        MagasinExecutions facade = MagasinMemoireShards.creer(s0, s1);
        EntretienMoteur entretien = entretien(facade, s1, "pod-b");
        assertThat(entretien.verrouOrphelins(0)).isNotEqualTo(entretien.verrouOrphelins(1));
        assertThat(entretien.verrouOrphelins(1)).contains("1");

        // pod-a démarre un run sur le shard 1 puis meurt (plus de battement)
        s1.battreInstance("pod-a", props.getMoteur().getInstanceTtlS(), clock.now());
        EtatRun r = demarre(s1, 1, "pod-a");
        horloge.maintenant = horloge.maintenant.plusSeconds(props.getMoteur().getInstanceTtlS() + 1);

        // le verrou du shard 1 est tenu par une autre réplique : ce shard n'est pas balayé
        assertThat(s1.prendreVerrou(entretien.verrouOrphelins(1), "pod-c", 30_000)).isTrue();
        entretien.balayerOrphelins(1, clock.now());
        assertThat(s1.run(r.productionId(), r.id()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        // le verrou du shard 0 est indépendant : son balayage ne touche pas le shard 1
        entretien.balayerOrphelins(0, clock.now());
        assertThat(s1.run(r.productionId(), r.id()).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);

        s1.rendreVerrou(entretien.verrouOrphelins(1), "pod-c");
        entretien.balayerOrphelins(1, clock.now());
        assertThat(s1.run(r.productionId(), r.id()).orElseThrow().statut()).isEqualTo(RunStatus.DONE_KO);
    }

    /** Executeur qui conclut le run tout de suite (DONE_OK) et compte ses lancements. */
    static class Terminant extends MoteurRedisTest.Executeur {
        final Map<Long, java.util.concurrent.atomic.AtomicInteger> lancements = new ConcurrentHashMap<>();
        final Map<Long, Long> productionDuRun = new ConcurrentHashMap<>();
        GardeRedis garde;
        MagasinExecutions facade;

        Terminant() { super(JobType.SHELL); }

        @Override public void dispatch(com.homelab.app.domain.Run run) {
            lancements.computeIfAbsent(run.getId(), k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
            EtatRun lu = facade.run(productionDuRun.get(run.getId()), run.getId()).orElseThrow();
            garde.terminer(run.getId(), lu.tentative(), RunStatus.DONE_OK, 0, "ok");
        }
    }

    /**
     * Bout en bout à deux shards, boucles lancées : des productions routées par un vrai ShardRouter(2) sont prises sur LEUR
     * shard, lancées, terminées et closes exactement une fois (une prise sur la mauvaise file ou un double traitement échoue).
     */
    @Test
    void deuxShardsDeBoutEnBoutChaqueRunUneSeuleFois() throws Exception {
        props.getMoteur().setPriseMs(5);
        MagasinMemoire[] spies = new MagasinMemoire[2];
        Map<Long, java.util.concurrent.atomic.AtomicInteger> prises = new ConcurrentHashMap<>();
        Map<Long, java.util.concurrent.atomic.AtomicInteger> clotures = new ConcurrentHashMap<>();
        java.util.List<String> erreursDeShard = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        for (int i = 0; i < 2; i++) {
            final int shard = i;
            spies[i] = Mockito.spy(new MagasinMemoire());
            Mockito.doAnswer(inv -> {
                @SuppressWarnings("unchecked")
                List<Prise> res = (List<Prise>) inv.callRealMethod();
                for (Prise p : res) {
                    prises.computeIfAbsent(p.runId(), k -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
                    if (ROUTEUR.shardDe(p.productionId()) != shard) {
                        erreursDeShard.add("run " + p.runId() + " pris sur le shard " + shard);
                    }
                }
                return res;
            }).when(spies[i]).prendre(any(), anyInt(), anyInt(), anyInt(), any(), any());
            Mockito.doAnswer(inv -> {
                boolean fait = (boolean) inv.callRealMethod();
                if (fait) {
                    clotures.computeIfAbsent((Long) inv.getArgument(0), k -> new java.util.concurrent.atomic.AtomicInteger())
                            .incrementAndGet();
                }
                return fait;
            }).when(spies[i]).cloturer(Mockito.anyLong(), any(), any());
        }
        MagasinExecutions facade = MagasinMemoireShards.creer(ROUTEUR, spies);
        Terminant exec = new Terminant();
        exec.facade = facade;
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-a");
        exec.garde = new GardeRedis(facade, lease, clock, registre, source, metrics);
        EntretienMoteur entretien = new EntretienMoteur(facade, source, List.of(exec), exec.garde, clock, props, registre, "pod-a");
        MoteurRedis moteur = new MoteurRedis(facade, source, List.of(exec), mock(MetriquesSla.class), metrics, props, clock,
                "pod-a", entretien);

        // 4 productions par shard, chacune de 2 runs, sur une chaîne routée vers ce shard
        java.util.List<Long> productions = new java.util.ArrayList<>();
        long chaine = 0;
        for (int shard = 0; shard < 2; shard++) {
            do {
                chaine++;
            } while (ROUTEUR.shardDeChaine(chaine) != shard);
            for (int k = 0; k < 4; k++) {
                long p = idDuShard(shard);
                long r1 = idDuShard(shard);
                long r2 = idDuShard(shard);
                exec.productionDuRun.put(r1, p);
                exec.productionDuRun.put(r2, p);
                facade.creerProduction(new EtatProduction(p, chaine, LocalDate.of(2026, 11, 23), k, ProductionStatus.PENDING, 1, null),
                        List.of(new EtatRun(r1, p, r1, r1, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null),
                                new EtatRun(r2, p, r2, r2, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
                productions.add(p);
            }
        }

        BoucleMoteur boucle = new BoucleMoteur(moteur, props, entretien);
        boucle.demarrer();
        try {
            long limite = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < limite && !productions.stream().allMatch(
                    p -> facade.production(p).map(x -> x.statut() == ProductionStatus.DONE_OK).orElse(false))) {
                Thread.sleep(20);
            }
            Thread.sleep(300); // laisse une chance à un double traitement de se produire
        } finally {
            boucle.arreter();
        }

        assertThat(erreursDeShard).isEmpty();
        assertThat(productions).allSatisfy(p -> assertThat(facade.production(p).orElseThrow().statut())
                .isEqualTo(ProductionStatus.DONE_OK));
        assertThat(exec.lancements).hasSize(16).allSatisfy((id, n) -> assertThat(n.get()).as("lancements du run %d", id).isEqualTo(1));
        assertThat(prises).hasSize(16).allSatisfy((id, n) -> assertThat(n.get()).as("prises du run %d", id).isEqualTo(1));
        assertThat(clotures).hasSize(8).allSatisfy((id, n) -> assertThat(n.get()).as("clôtures de la production %d", id).isEqualTo(1));
    }
}
