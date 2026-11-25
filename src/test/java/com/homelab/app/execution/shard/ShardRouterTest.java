package com.homelab.app.execution.shard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ShardRouterTest {

    @Test
    void shardDeRetrouveLeResidu() {
        assertEquals(1, new ShardRouter(3).shardDe(10L));
        assertEquals(2, new ShardRouter(3).shardDe(-1L));
    }

    @Test
    void unSeulShardRenvoieToujoursZero() {
        ShardRouter r = new ShardRouter(1);
        assertTrue(r.unSeulShard());
        for (long id : new long[] {0, 1, 7, 12345, Long.MAX_VALUE, -5}) {
            assertEquals(0, r.shardDeChaine(id));
            assertEquals(0, r.shardDe(id));
        }
    }

    @Test
    void chainesReparties() {
        ShardRouter r = new ShardRouter(2);
        assertFalse(r.unSeulShard());
        int[] n = new int[2];
        for (long id = 1; id <= 2000; id++) {
            n[r.shardDeChaine(id)]++;
        }
        for (int c : n) {
            assertTrue(c >= 800 && c <= 1200, "répartition déséquilibrée : " + c);
        }
    }

    @Test
    void stableEntreAppels() {
        ShardRouter a = new ShardRouter(5);
        ShardRouter b = new ShardRouter(5);
        for (long id = 0; id < 100; id++) {
            assertEquals(a.shardDeChaine(id), a.shardDeChaine(id));
            assertEquals(a.shardDeChaine(id), b.shardDeChaine(id));
        }
    }

    @Test
    void refuseZeroShard() {
        assertThrows(IllegalArgumentException.class, () -> new ShardRouter(0));
        assertThrows(IllegalArgumentException.class, () -> new ShardRouter(-2));
    }
}
