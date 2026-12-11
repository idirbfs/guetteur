package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

class ClientNrpeTest {

    private static final Duration DELAI = Duration.ofSeconds(2);

    @Test
    void envoieLaCommandeEtLitLaReponseEnClair() throws Exception {
        try (var demon = new FauxDemonNrpe(false)) {
            demon.code = 1;
            demon.texte = "LOAD WARNING | load1=2.3";
            var r = new ClientNrpe().interroger("127.0.0.1", demon.port(), "check_load", DELAI, false);
            assertEquals(1, r.code());
            assertEquals("LOAD WARNING | load1=2.3", r.texte());
            assertEquals(List.of("check_load"), demon.recues);
        }
    }

    @Test
    void parleEnTlsAnonymeCommeLesAgentsNrpe() throws Exception {
        try (var demon = new FauxDemonNrpe(true)) {
            demon.texte = "OK - via ADH";
            var r = new ClientNrpe().interroger("127.0.0.1", demon.port(), "check_users!5!10", DELAI, true);
            assertEquals(0, r.code());
            assertEquals("OK - via ADH", r.texte());
            assertEquals(List.of("check_users!5!10"), demon.recues);
        }
    }

    @Test
    void uneConnexionRefuseeDonneLeMessageDeCheckNrpe() throws IOException {
        int port;
        try (var libre = new ServerSocket(0)) {
            port = libre.getLocalPort();
        }
        var erreur = assertThrows(IOException.class,
                () -> new ClientNrpe().interroger("127.0.0.1", port, "check_load", DELAI, false));
        assertEquals("connect to address 127.0.0.1 and port " + port + ": Connection refused", erreur.getMessage());
    }

    @Test
    void unDemonQuiNeRepondPasDepasseLeDelai() throws Exception {
        try (var demon = new FauxDemonNrpe(false)) {
            demon.comportement = FauxDemonNrpe.Comportement.SE_TAIT;
            long debut = System.nanoTime();
            var erreur = assertThrows(SocketTimeoutException.class,
                    () -> new ClientNrpe().interroger("127.0.0.1", demon.port(), "check_load", Duration.ofSeconds(1), false));
            assertEquals("CHECK_NRPE: Socket timeout after 1 seconds.", erreur.getMessage());
            assertTrue(Duration.ofNanos(System.nanoTime() - debut).toMillis() < 2500, "rend la main au délai, pas plus tard");
        }
    }

    @Test
    void uneReponseCoupeeEstUneErreur() throws Exception {
        try (var demon = new FauxDemonNrpe(false)) {
            demon.comportement = FauxDemonNrpe.Comportement.COUPE_EN_COURS;
            var erreur = assertThrows(IOException.class,
                    () -> new ClientNrpe().interroger("127.0.0.1", demon.port(), "check_load", DELAI, false));
            assertEquals("CHECK_NRPE: Error receiving data from daemon.", erreur.getMessage());
        }
    }

    /** Contre un vrai démon NRPE (ADH) : {@code mvn test -Dtest.nrpe=127.0.0.1:5666}, commande {@code check_users}. */
    @Test
    @EnabledIfSystemProperty(named = "test.nrpe", matches = ".+:\\d+")
    void parleAUnVraiDemonNrpe() throws Exception {
        String[] adresse = System.getProperty("test.nrpe").split(":");
        var r = new ClientNrpe().interroger(adresse[0], Integer.parseInt(adresse[1]), "check_users", DELAI, true);
        assertTrue(r.texte().startsWith("USERS "), r.texte());
    }
}
