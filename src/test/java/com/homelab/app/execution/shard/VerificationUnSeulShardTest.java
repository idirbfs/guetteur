package com.homelab.app.execution.shard;

import com.homelab.app.execution.redis.MagasinRedis;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Un seul shard : Redis injoignable au démarrage ne fait pas échouer le contexte ; une garde différente le refuse. */
class VerificationUnSeulShardTest {

    @Test
    void redisInjoignableAuDemarrageNeFaitPasEchouerEtRetente() throws Exception {
        AtomicInteger appels = new AtomicInteger();
        CountDownLatch reussi = new CountDownLatch(1);
        VerificationUnSeulShard v = new VerificationUnSeulShard(() -> {
            if (appels.incrementAndGet() < 3) {
                throw new io.lettuce.core.RedisConnectionException("Redis arrêté");
            }
            reussi.countDown();
        }, 20);
        try {
            assertThatCode(v::afterSingletonsInstantiated).doesNotThrowAnyException();
            assertThat(reussi.await(5, TimeUnit.SECONDS)).as("garde enregistrée dès que Redis répond").isTrue();
        } finally {
            v.destroy();
        }
    }

    @Test
    void gardeDifferenteRefuseLeDemarrage() {
        VerificationUnSeulShard v = new VerificationUnSeulShard(() -> {
            throw new MagasinRedis.ShardsIncoherents("vider Redis");
        }, 20);
        assertThatThrownBy(v::afterSingletonsInstantiated).isInstanceOf(MagasinRedis.ShardsIncoherents.class)
                .hasMessageContaining("vider Redis");
    }
}
