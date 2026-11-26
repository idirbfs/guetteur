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

    /**
     * Valeurs figées (calculées hors du code, splitmix64 de l'identifiant puis résidu non négatif) : si le hachage change, les
     * chaînes changent de shard sur un Redis existant. Modifier ces valeurs impose de changer VERSION_HACHAGE.
     */
    @Test
    void repartitionFigee() {
        long[] ids = {1, 2, 3, 5, 10, 100, 12345, -1, Long.MAX_VALUE};
        int[] deux = {1, 0, 1, 0, 0, 0, 0, 0, 1};
        int[] trois = {1, 0, 0, 2, 1, 2, 2, 1, 0};
        ShardRouter r2 = new ShardRouter(2);
        ShardRouter r3 = new ShardRouter(3);
        for (int i = 0; i < ids.length; i++) {
            assertEquals(deux[i], r2.shardDeChaine(ids[i]), "N=2, id " + ids[i]);
            assertEquals(trois[i], r3.shardDeChaine(ids[i]), "N=3, id " + ids[i]);
        }
    }
}
