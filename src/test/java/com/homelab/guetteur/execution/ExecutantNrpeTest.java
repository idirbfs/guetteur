package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExecutantNrpeTest {

    @TempDir
    Path plugins;

    private String checkNrpe() {
        return plugins.resolve("check_nrpe").toString();
    }

    private void binaireDeSubstitution() throws IOException {
        Path script = plugins.resolve("check_nrpe");
        Files.writeString(script, "#!/bin/sh\necho \"PROCESSUS $*\"; exit 0\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
    }

    private Executant executant(boolean natif) {
        return new Executant(List.of(plugins), Duration.ofSeconds(5), natif);
    }

    @Test
    void lAppelEstFaitEnInterneSansLeBinaire() throws Exception {
        try (var demon = new FauxDemonNrpe(false)) {
            demon.code = 2;
            demon.texte = "DISQUE CRITICAL - plein | libre=1%";
            var r = executant(true).executer(List.of(checkNrpe(), "-H", "127.0.0.1", "-p",
                    String.valueOf(demon.port()), "-n", "-c", "check_disk", "-a", "10%", "/var"));
            assertEquals(2, r.code());
            assertEquals("DISQUE CRITICAL - plein", r.sortie());
            assertEquals("libre=1%", r.mesures());
            assertEquals(List.of("check_disk!10%!/var"), demon.recues);
            assertTrue(Files.notExists(plugins.resolve("check_nrpe")), "le binaire n'existe pas et n'est pas nécessaire");
        }
    }

    @Test
    void uneConnexionRefuseeEstCritical() throws Exception {
        int port;
        try (var libre = new ServerSocket(0)) {
            port = libre.getLocalPort();
        }
        var r = executant(true).executer(List.of(checkNrpe(), "-H", "127.0.0.1", "-p", String.valueOf(port), "-n",
                "-c", "check_load"));
        assertEquals(2, r.code());
        assertEquals("connect to address 127.0.0.1 and port " + port + ": Connection refused", r.sortie());
    }

    @Test
    void unDelaiDepasseEstCriticalSauAvecOptionU() throws Exception {
        try (var demon = new FauxDemonNrpe(false)) {
            demon.comportement = FauxDemonNrpe.Comportement.SE_TAIT;
            String port = String.valueOf(demon.port());
            var critique = executant(true).executer(List.of(checkNrpe(), "-H", "127.0.0.1", "-p", port, "-n", "-t", "1",
                    "-c", "check_load"));
            assertEquals(2, critique.code());
            assertEquals("CHECK_NRPE: Socket timeout after 1 seconds.", critique.sortie());
            var inconnu = executant(true).executer(List.of(checkNrpe(), "-H", "127.0.0.1", "-p", port, "-n", "-t", "1",
                    "-u", "-c", "check_load"));
            assertEquals(3, inconnu.code());
        }
    }

    @Test
    void uneOptionNonGereeLanceLeBinaire() throws Exception {
        binaireDeSubstitution();
        var r = executant(true).executer(List.of(checkNrpe(), "-H", "h", "-c", "x", "-3"));
        assertEquals(0, r.code());
        assertEquals("PROCESSUS -H h -c x -3", r.sortie());
    }

    @Test
    void sansLeMoteurInterneOnLanceToujoursLeBinaire() throws Exception {
        binaireDeSubstitution();
        var r = executant(false).executer(List.of(checkNrpe(), "-H", "h", "-c", "x"));
        assertEquals("PROCESSUS -H h -c x", r.sortie());
    }

    @Test
    void lAllowlistDesRepertoiresResteAppliquee() {
        var r = executant(true).executer(List.of("/tmp/ailleurs/check_nrpe", "-H", "h", "-c", "x"));
        assertEquals(3, r.code());
        assertTrue(r.sortie().startsWith("plugin non autorisé"), r.sortie());
    }
}
