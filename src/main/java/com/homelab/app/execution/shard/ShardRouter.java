package com.homelab.app.execution.shard;

/**
 * Routage vers les instances Redis du moteur (shards). Les chaînes sont réparties par un mélange splitmix64 de leur
 * identifiant (des identifiants consécutifs ne tombent pas tous sur le même shard) ; les autres identifiants (runs,
 * productions) suivent un simple résidu, de sorte qu'un bloc d'identifiants reste porté par un seul shard.
 */
public final class ShardRouter {

    private final int shards;

    public ShardRouter(int shards) {
        if (shards < 1) {
            throw new IllegalArgumentException("Le nombre de shards doit être au moins 1 : " + shards);
        }
        this.shards = shards;
    }

    public int shards() {
        return shards;
    }

    public boolean unSeulShard() {
        return shards == 1;
    }

    /** Shard d'une chaîne : identifiant mélangé (splitmix64) puis résidu. */
    public int shardDeChaine(long chaineId) {
        if (shards == 1) {
            return 0;
        }
        long z = chaineId + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z = z ^ (z >>> 31);
        return (int) Math.floorMod(z, (long) shards);
    }

    /** Shard d'un identifiant quelconque : résidu. */
    public int shardDe(long id) {
        return (int) Math.floorMod(id, (long) shards);
    }
}
