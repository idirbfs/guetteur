package com.homelab.app.execution.shard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homelab.app.execution.redis.MagasinRedis;
import com.homelab.app.scheduler.SchedulerProperties;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

class InstancesRedisTest {

    private InstancesRedis instances;

    private static SchedulerProperties props(String hotes, int coordinateur) {
        SchedulerProperties p = new SchedulerProperties();
        p.getMoteur().setRedisHote("localhost");
        p.getMoteur().setRedisHotes(hotes);
        p.getMoteur().setRedisCoordinateur(coordinateur);
        return p;
    }

    @AfterEach
    void fermer() {
        if (instances != null) {
            instances.fermer();
            instances = null;
        }
    }

    @Test
    void uneSeuleInstanceParDefaut() {
        instances = new InstancesRedis(props("", 0));
        assertThat(instances.magasins()).hasSize(1);
        assertThat(instances.coordinateur()).isSameAs(instances.magasins().get(0));
    }

    @Test
    void deuxHotesDonnentDeuxMagasins() {
        instances = new InstancesRedis(props("a:1,b:2/14", 0));
        assertThat(instances.magasins()).hasSize(2);
    }

    @Test
    void coordinateurParDefautEstLeShardZero() {
        instances = new InstancesRedis(props("a:1,b:2", 0));
        assertThat(instances.coordinateur()).isSameAs(instances.magasins().get(0));
        instances.fermer();
        instances = new InstancesRedis(props("a:1,b:2", 1));
        assertThat(instances.coordinateur()).isSameAs(instances.magasins().get(1));
    }

    @Test
    void indexDeCoordinateurHorsListeRefuse() {
        assertThatThrownBy(() -> new InstancesRedis(props("a:1,b:2", 2)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("redis-coordinateur");
    }

    @Test
    void sentinellesRefuseesAvecPlusieursShards() {
        SchedulerProperties p = props("a:1,b:2", 0);
        p.getMoteur().setRedisSentinelles("s:26379");
        assertThatThrownBy(() -> new InstancesRedis(p)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sentinelles");
    }

    @Test
    void hoteInjoignableRefuseSansRepliSurUnShard() {
        instances = new InstancesRedis(props("localhost:1,localhost:2", 0));
        assertThatThrownBy(() -> instances.verifier()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("localhost:1");
    }

    @Test
    @EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
    void demarrageRefuseSiLeNombreDeShardsDiffere() {
        RedisClient c = RedisClient.create(System.getProperty("test.redis.url"));
        try (StatefulRedisConnection<String, String> cx = c.connect()) {
            cx.sync().del("app0000:shards");
            MagasinRedis m = new MagasinRedis(c);
            try {
                m.verifierShards(2);
                m.verifierShards(2); // idempotent
                assertThatThrownBy(() -> m.verifierShards(3)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("vider Redis");
                assertThatThrownBy(() -> m.verifierShards(1)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("vider Redis");
            } finally {
                cx.sync().del("app0000:shards");
                m.fermer();
            }
        } finally {
            c.shutdown();
        }
    }

    /** Position, coordinateur et version du hachage sont gardés comme N : un redis-hotes réordonné est refusé. */
    @Test
    @EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
    void gardeRefuseOrdreCoordinateurEtHachageDifferents() {
        RedisClient c = RedisClient.create(System.getProperty("test.redis.url"));
        try (StatefulRedisConnection<String, String> cx = c.connect()) {
            cx.sync().del("app0000:shards");
            MagasinRedis m = new MagasinRedis(c);
            try {
                m.verifierShards(0, 2, 0);
                m.verifierShards(0, 2, 0); // idempotent
                assertThatThrownBy(() -> m.verifierShards(1, 2, 0)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("vider Redis").hasMessageContaining("shard=0/2");
                assertThatThrownBy(() -> m.verifierShards(0, 2, 1)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("coord=0");
                cx.sync().set("app0000:shards", "shard=0/2;coord=0;hash=ancien");
                assertThatThrownBy(() -> m.verifierShards(0, 2, 0)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("hash=ancien");
                cx.sync().set("app0000:shards", "2"); // ancienne garde : N seul, complétée
                m.verifierShards(0, 2, 0);
                assertThat(cx.sync().get("app0000:shards")).isEqualTo("shard=0/2;coord=0;hash=splitmix64-v1");
                cx.sync().del("app0000:shards");
                m.verifierShards(1);
                assertThat(cx.sync().get("app0000:shards")).isEqualTo("shard=0/1;coord=0;hash=splitmix64-v1");
            } finally {
                cx.sync().del("app0000:shards");
                m.fermer();
            }
        } finally {
            c.shutdown();
        }
    }

    /** Un seul shard décrit par redis-hotes (redis-hote vide) : l'entrée est honorée par le magasin historique. */
    @Test
    void uneSeuleEntreeDeRedisHotesEstHonoreeSansRedisHote() {
        SchedulerProperties p = new SchedulerProperties();
        p.getMoteur().setRedisHote("");
        p.getMoteur().setRedisHotes("localhost:1/3");
        MagasinRedis m = new MagasinRedis(p); // ne lève plus « exige redis-hote » ; la connexion est paresseuse
        try {
            assertThat(p.getMoteur().shards()).isEqualTo(1);
            assertThatThrownBy(m::ping).isNotInstanceOf(IllegalArgumentException.class);
        } finally {
            m.fermer();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
    void uneSeuleEntreeDeRedisHotesJointLeRedisIndique() {
        java.net.URI u = java.net.URI.create(System.getProperty("test.redis.url"));
        SchedulerProperties p = new SchedulerProperties();
        p.getMoteur().setRedisHote("");
        p.getMoteur().setRedisHotes(u.getHost() + ":" + u.getPort() + u.getPath());
        MagasinRedis m = new MagasinRedis(p);
        try {
            m.ping();
        } finally {
            m.fermer();
        }
    }
}
