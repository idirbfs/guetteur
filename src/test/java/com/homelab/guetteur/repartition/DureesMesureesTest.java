package com.homelab.guetteur.repartition;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

class DureesMesureesTest {

    @Test
    void lesDureesVientDesEtatsEtLesReglagesGenerauxEtLesEtatsIllisiblesSontIgnores() {
        var durees = DureesMesurees.de(Map.of(
                "h\ns", "{\"state\":0,\"execution_time\":1.5}",
                "h\n", "{\"state\":0,\"execution_time\":0}",
                "\u0001statut:0", "{\"execution_time\":9}",
                "casse\ns", "pas du json"));
        assertEquals(Map.of("h\ns", 1.5), durees);
    }
}
