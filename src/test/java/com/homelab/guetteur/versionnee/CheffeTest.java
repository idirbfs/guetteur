package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class CheffeTest {

    @Test
    void sansRedisLInstanceEstChefeDesQuElleLeDemande() {
        var cheffe = new Cheffe("", "cle", Duration.ofSeconds(15));
        assertFalse(cheffe.detenu(), "rien n'a encore été demandé");
        assertTrue(cheffe.getAsBoolean());
        assertTrue(cheffe.detenu());
    }
}
