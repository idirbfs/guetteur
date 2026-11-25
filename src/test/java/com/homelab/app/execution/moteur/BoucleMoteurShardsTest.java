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

    /** Run RUNNING démarré par {@code instance} sur le magasin d'un shard. */
    private EtatRun demarre(MagasinMemoire shard, String instance) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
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
        EtatRun r = demarre(s1, "pod-a");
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
}
