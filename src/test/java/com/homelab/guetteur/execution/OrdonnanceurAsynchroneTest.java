package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrdonnanceurAsynchroneTest {

    @TempDir
    Path plugins;

    private static final Duration LONG = Duration.ofSeconds(60);

    private Donnees donnees(int services, List<String> arguments) {
        var liste = new ArrayList<Configuration.Supervise>();
        for (int i = 0; i < services; i++) {
            liste.add(new Configuration.Supervise("h", "s" + i, "h", "127.0.0.1", "c", arguments, LONG, LONG, 1));
        }
        return new Donnees(new Configuration(
                List.of(new Configuration.Supervise("h", null, "h", "127.0.0.1", "c", List.of(plugins.resolve("hote").toString()),
                        LONG, LONG, 1)),
                liste));
    }

    private void lancerTout(Ordonnanceur ordonnanceur, Donnees donnees) {
        for (var cible : donnees.surveilles()) {
            ordonnanceur.relancer(cible, 0, true);
        }
    }

    private static void attendre(java.util.function.BooleanSupplier condition, long maxMs) throws InterruptedException {
        for (long fin = System.currentTimeMillis() + maxMs; !condition.getAsBoolean() && System.currentTimeMillis() < fin;) {
            Thread.sleep(20);
        }
    }

    @Test
    void lesAppelsNrpeNeSontPasLimitesParLeNombreDeFilsDeControle() throws Exception {
        try (var demon = new FauxDemonNrpe(false)) {
            demon.delaiReponseMs = 1500;
            var args = List.of(plugins.resolve("check_nrpe").toString(), "-H", "127.0.0.1", "-p",
                    String.valueOf(demon.port()), "-n", "-c", "check_load");
            var donnees = donnees(8, args);
            var executant = new Executant(List.of(plugins), Duration.ofSeconds(10), true);
            try (var ordonnanceur = new Ordonnanceur(donnees, executant, 2)) {
                ordonnanceur.demarrer();
                lancerTout(ordonnanceur, donnees);
                attendre(() -> demon.recues.size() >= 8, 1200);
                assertEquals(8, demon.maximumSimultane(), "8 appels en vol avec 2 contrôles parallèles");
            }
        }
    }

    @Test
    void lesProcessusRestentLimitesAuNombreDeParalleles() throws Exception {
        Path actifs = Files.createDirectory(plugins.resolve("actifs"));
        Path journal = plugins.resolve("journal");
        Path script = plugins.resolve("p");
        Files.writeString(script, "#!/bin/sh\ntouch '" + actifs + "'/$$; sleep 0.4; ls '" + actifs + "' | wc -l >> '"
                + journal + "'; rm '" + actifs + "'/$$; echo OK\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        var donnees = donnees(6, List.of(script.toString()));
        var executant = new Executant(List.of(plugins), Duration.ofSeconds(10), true);
        try (var ordonnanceur = new Ordonnanceur(donnees, executant, 2)) {
            ordonnanceur.demarrer();
            lancerTout(ordonnanceur, donnees);
            attendre(() -> lignes(journal) >= 6, 5000);
            assertEquals(6, lignes(journal), "les six processus ont tourné");
            int plusGrand = Files.readAllLines(journal).stream().mapToInt(l -> Integer.parseInt(l.trim())).max().orElse(0);
            assertTrue(plusGrand <= 2, "au plus 2 processus à la fois, vu : " + plusGrand);
        }
    }

    private static long lignes(Path journal) {
        try {
            return Files.exists(journal) ? Files.readAllLines(journal).size() : 0;
        } catch (IOException e) {
            return 0;
        }
    }
}
