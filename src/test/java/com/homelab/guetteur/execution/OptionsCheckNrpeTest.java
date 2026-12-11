package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class OptionsCheckNrpeTest {

    @Test
    void lesValeursParDefautSontCellesDeCheckNrpe() {
        var o = OptionsCheckNrpe.lire(List.of("-H", "10.0.0.5", "-c", "check_load")).orElseThrow();
        assertEquals("10.0.0.5", o.hote());
        assertEquals(5666, o.port());
        assertEquals("check_load", o.commande());
        assertTrue(o.tls());
        assertFalse(o.inconnuSiDelai());
        assertEquals(Duration.ofSeconds(10), o.delai());
    }

    @Test
    void toutesLesOptionsConnuesEtLesArgumentsEnFinDeLigne() {
        var o = OptionsCheckNrpe.lire(List.of("-H", "h", "-p", "6000", "-n", "-u", "-t", "3", "-2", "-c", "check_disk",
                "-a", "20%", "/var")).orElseThrow();
        assertEquals(6000, o.port());
        assertFalse(o.tls());
        assertTrue(o.inconnuSiDelai());
        assertEquals(Duration.ofSeconds(3), o.delai());
        assertEquals("check_disk!20%!/var", o.commande());
    }

    @Test
    void sansHoteOuSansCommandeOnLaisseLePluginAfficherSonAide() {
        assertTrue(OptionsCheckNrpe.lire(List.of("-c", "check_load")).isEmpty());
        assertTrue(OptionsCheckNrpe.lire(List.of("-H", "h")).isEmpty());
    }

    @Test
    void uneOptionInconnueOuUneValeurInvalideRenvoieAuBinaire() {
        assertTrue(OptionsCheckNrpe.lire(List.of("-H", "h", "-c", "x", "-3")).isEmpty(), "paquets v3");
        assertTrue(OptionsCheckNrpe.lire(List.of("-H", "h", "-c", "x", "-C", "/ca.pem")).isEmpty(), "certificats");
        assertTrue(OptionsCheckNrpe.lire(List.of("-H", "h", "-c", "x", "-t", "dix")).isEmpty());
        assertTrue(OptionsCheckNrpe.lire(List.of("-H", "h", "-c", "x", "-p")).isEmpty(), "valeur manquante");
    }
}
