package com.homelab.app.execution.shard;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.EtatProduction;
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
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Barrière des liens entre shards : relais sortant {@code aNotifier} (spec 5.5), bases 15 et 14 vidées avant chaque test. */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class BarriereShardsTest {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final LocalDate JOUR = LocalDate.of(2026, 11, 23);
    private static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 80_000_000L);

    private static RedisClient client15;
    private static RedisClient client14;
    private static StatefulRedisConnection<String, String> cx15;
    private static StatefulRedisConnection<String, String> cx14;
    private MagasinShards m;
    private RelaisBarriere relais;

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
        m = new MagasinShards(ROUTEUR, List.of(new MagasinRedis(client15, 0, 100), new MagasinRedis(client14, 0, 100)), 0);
        relais = new RelaisBarriere(m, () -> T0);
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

    private static long idSur(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard);
        return id;
    }

    /** Production (chaîne = production) sans run sur {@code shard}. */
    private long creer(int shard) {
        long p = idSur(shard);
        m.creerProduction(new EtatProduction(p, p, JOUR, 0, ProductionStatus.PENDING, 1, null), List.of());
        return p;
    }

    private MagasinRedis redis(int shard) {
        return (MagasinRedis) m.pourShard(shard);
    }

    /** B sur le shard {@code sB} attend la chaîne de A (shard {@code sA}) ; B retirée de la file d'évaluation. */
    private long[] attente(int sA, int sB) {
        long a = creer(sA);
        long b = creer(sB);
        m.inscrireDependante(b, a, JOUR);
        m.evaluee(b);
        assertThat(m.pourShard(sB).aEvaluer(T0, 100)).doesNotContain(b);
        return new long[]{a, b};
    }

    @Test
    void clotureNotifieUneDependanteSurUnAutreShard() {
        long[] ab = attente(0, 1);
        assertThat(m.cloturer(ab[0], ProductionStatus.DONE_OK, T0)).isTrue();
        assertThat(redis(0).notificationsASortir(100)).containsExactly(ab[1]);
        assertThat(m.pourShard(1).aEvaluer(T0, 100)).doesNotContain(ab[1]);
        assertThat(m.dependantes(ab[0], JOUR)).isEmpty();

        relais.cycle();

        assertThat(m.pourShard(1).aEvaluer(T0, 100)).contains(ab[1]);
        assertThat(redis(0).notificationsASortir(100)).isEmpty();
    }

    @Test
    void notificationLivreeDeuxFoisSansEffetEnDouble() {
        long[] ab = attente(0, 1);
        m.cloturer(ab[0], ProductionStatus.DONE_OK, T0);
        redis(0).reinscrire(ab[1], T0); // première livraison sans acquittement
        relais.cycle();
        relais.cycle();
        assertThat(m.pourShard(1).aEvaluer(T0, 100)).containsOnlyOnce(ab[1]);
        assertThat(redis(0).notificationsASortir(100)).isEmpty();
    }

    @Test
    void notificationNonPerdueSiLeRelaisSArreteAvantLAcquittement() {
        long[] ab = attente(0, 1);
        m.cloturer(ab[0], ProductionStatus.DONE_OK, T0);
        // le relais livre puis s'arrête avant l'acquittement : la notification reste, redélivrée sans double effet
        m.reinscrire(ab[1], T0);
        assertThat(redis(0).notificationsASortir(100)).containsExactly(ab[1]);
        // redémarrage : un nouveau relais reprend
        new RelaisBarriere(m, () -> T0).cycle();
        assertThat(redis(0).notificationsASortir(100)).isEmpty();
        assertThat(m.pourShard(1).aEvaluer(T0, 100)).containsOnlyOnce(ab[1]);
    }

    @Test
    void clotureNotifieeRelaisArreteEstLivreePlusTard() {
        long[] ab = attente(1, 0);
        m.cloturer(ab[0], ProductionStatus.DONE_OK, T0);
        assertThat(redis(1).notificationsASortir(100)).containsExactly(ab[1]);
        assertThat(m.pourShard(0).aEvaluer(T0, 100)).doesNotContain(ab[1]);
        relais.cycle(1);
        assertThat(m.pourShard(0).aEvaluer(T0, 100)).contains(ab[1]);
    }

    /**
     * B attend A1 et A2 ; B est notifiée à la clôture de A1, le relais la réinscrit, puis A2 se clôt AVANT l'acquittement :
     * cette seconde notification ne doit pas être effacée par l'acquittement de la première.
     */
    @Test
    void clotureEntreReinscriptionEtAcquittementNEstPasPerdue() {
        MagasinRedis[] spies = {org.mockito.Mockito.spy(new MagasinRedis(client15, 0, 100)),
                org.mockito.Mockito.spy(new MagasinRedis(client14, 0, 100))};
        MagasinShards sm = new MagasinShards(ROUTEUR, List.of(spies), 0);
        long a1 = idSur(0);
        long a2 = idSur(0);
        long b = idSur(1);
        for (long p : new long[]{a1, a2, b}) {
            sm.creerProduction(new EtatProduction(p, p, JOUR, 0, ProductionStatus.PENDING, 1, null), List.of());
        }
        sm.inscrireDependante(b, a1, JOUR);
        sm.inscrireDependante(b, a2, JOUR);
        sm.evaluee(b);
        assertThat(sm.cloturer(a1, ProductionStatus.DONE_OK, T0)).isTrue();
        org.mockito.Mockito.doAnswer(inv -> {
            inv.callRealMethod();
            assertThat(sm.cloturer(a2, ProductionStatus.DONE_OK, T0)).isTrue(); // clôture concurrente de la 2e source
            return null;
        }).when(spies[1]).reinscrire(org.mockito.ArgumentMatchers.eq(b), org.mockito.ArgumentMatchers.any());

        new RelaisBarriere(sm, () -> T0).cycle(0);

        assertThat(spies[0].notificationsASortir(100)).as("notification de A2 conservée").containsExactly(b);
        org.mockito.Mockito.doCallRealMethod().when(spies[1]).reinscrire(org.mockito.ArgumentMatchers.eq(b), org.mockito.ArgumentMatchers.any());
        new RelaisBarriere(sm, () -> T0).cycle(0);
        assertThat(spies[0].notificationsASortir(100)).isEmpty();
    }

    @Test
    void memeShardNePasseParLeRelais() {
        long a = creer(0);
        long b = creer(0);
        m.inscrireDependante(b, a, JOUR);
        m.evaluee(b);
        m.cloturer(a, ProductionStatus.DONE_OK, T0);
        assertThat(redis(0).notificationsASortir(100)).isEmpty();
        assertThat(m.pourShard(0).aEvaluer(T0, 100)).contains(b);
    }

    @Test
    void barriereCompleteSurDeuxShards() {
        long[] ab = attente(0, 1);
        relais.cycle();
        assertThat(m.pourShard(1).aEvaluer(T0, 100)).doesNotContain(ab[1]); // A n'est pas close : B attend
        m.cloturer(ab[0], ProductionStatus.DONE_OK, T0);
        relais.cycle();
        assertThat(m.pourShard(1).aEvaluer(T0, 100)).contains(ab[1]);
        assertThat(m.production(ab[0]).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
    }
}
