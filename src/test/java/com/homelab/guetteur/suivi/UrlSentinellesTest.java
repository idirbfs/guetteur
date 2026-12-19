package com.homelab.guetteur.suivi;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.lettuce.core.RedisURI;
import org.junit.jupiter.api.Test;

/** Le format que la chart Helm donne à GUETTEUR_REDIS_URL pour un Redis répliqué (docs/exploitation, charts/guetteur). */
class UrlSentinellesTest {

    @Test
    void lUrlDesSentinellesNommeLeMaitreLeMotDePasseEtToutesLesSentinelles() {
        var uri = RedisURI.create("redis-sentinel://:secret@redis-0.redis:26379,redis-1.redis:26379,redis-2.redis:26379"
                + "/0?sentinelMasterId=guetteur");
        assertEquals("guetteur", uri.getSentinelMasterId());
        assertEquals(3, uri.getSentinels().size());
        assertEquals("redis-1.redis", uri.getSentinels().get(1).getHost());
        assertEquals(26379, uri.getSentinels().get(1).getPort());
        assertEquals(0, uri.getDatabase());
        assertEquals("secret", new String(uri.getCredentialsProvider().resolveCredentials().block().getPassword()));
    }
}
