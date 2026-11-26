package com.homelab.app.execution.shard;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.Test;

class ConfigurationShardsTest {

    private static int shards(String hotes) {
        SchedulerProperties.Moteur m = new SchedulerProperties.Moteur();
        m.setRedisHotes(hotes);
        return m.shards();
    }

    @Test
    void compteLesInstances() {
        assertEquals(1, shards(""));
        assertEquals(1, shards(null));
        assertEquals(1, shards("a:1"));
        assertEquals(2, shards("a:1,b:2"));
        assertEquals(2, shards(" a:1 , b:2 ,"));
    }

    @Test
    void leRouteurSuitLaConfiguration() {
        SchedulerProperties p = new SchedulerProperties();
        p.getMoteur().setRedisHotes("a:1,b:2,c:3");
        assertEquals(3, new ConfigurationShards().shardRouter(p).shards());
    }
}
