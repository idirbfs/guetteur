package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.Partage;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Répartition dynamique : des hôtes entrent et sortent de l'ordonnanceur sans l'arrêter. */
class OrdonnanceurChangementTest {

    @TempDir
    Path plugins;

    private String plugin(String nom, String corps) throws IOException {
        Path script = plugins.resolve(nom);
        Files.writeString(script, "#!/bin/sh\n" + corps + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script.toString();
    }

    private static Configuration.Supervise hote(String nom, String plugin) {
        var rapide = Duration.ofMillis(100);
        return new Configuration.Supervise(nom, null, nom, "127.0.0.1", "c", List.of(plugin), rapide, rapide, 1);
    }

    private static boolean verifie(Donnees donnees, String hote) {
        return Integer.valueOf(1).equals(donnees.trouver(hote, "").orElseThrow().ligne().get("has_been_checked"));
    }

    private static void attendre(java.util.function.BooleanSupplier condition, String message) throws InterruptedException {
        long limite = System.currentTimeMillis() + 5_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > limite) {
                throw new AssertionError(message);
            }
            Thread.sleep(20);
        }
    }

    @Test
    void unHoteAjouteEstControleEtUnHoteRetireNeLEstPlus() throws Exception {
        String ok = plugin("ok", "echo UP");
        var complete = new Configuration(List.of(hote("a", ok), hote("b", ok)), List.of());
        var donnees = new Donnees(Partage.restreindre(complete, Set.of("a")::contains));
        try (var ordonnanceur = new Ordonnanceur(donnees, new Executant(List.of(plugins), Duration.ofSeconds(2)), 4)) {
            donnees.surChangement(new Donnees.Ecouteur() {
                @Override
                public void ajoutes(List<Donnees.Surveille> objets) {
                    ordonnanceur.ajouter(objets);
                }

                @Override
                public void retires(List<Donnees.Surveille> objets) {
                    ordonnanceur.retirer(objets);
                }
            });
            ordonnanceur.demarrer();
            attendre(() -> verifie(donnees, "a"), "a contrôlé au départ");
            var a = donnees.trouver("a", "").orElseThrow();
            long dernier = ((Number) a.ligne().get("last_check")).longValue();

            donnees.appliquer(Partage.restreindre(complete, Set.of("b")::contains));
            attendre(() -> verifie(donnees, "b"), "b contrôlé après son arrivée");

            // a est parti : plus aucun contrôle, plus aucun résultat appliqué à sa ligne
            Thread.sleep(300);
            long apresRetrait = ((Number) a.ligne().get("last_check")).longValue();
            Thread.sleep(800);
            assertEquals(apresRetrait, ((Number) a.ligne().get("last_check")).longValue(), "a n'est plus contrôlé");
            assertTrue(apresRetrait >= dernier);
            // b continue
            long b1 = ((Number) donnees.trouver("b", "").orElseThrow().ligne().get("last_check")).longValue();
            Thread.sleep(1_500);
            long b2 = ((Number) donnees.trouver("b", "").orElseThrow().ligne().get("last_check")).longValue();
            assertNotEquals(b1, b2, "b est contrôlé en continu");
        }
    }

    @Test
    void unHoteQuiResteNEstPasReplanifieNiRelance() throws Exception {
        String ok = plugin("ok", "echo UP");
        var complete = new Configuration(List.of(hote("a", ok), hote("b", ok)), List.of());
        var donnees = new Donnees(Partage.restreindre(complete, Set.of("a", "b")::contains));
        try (var ordonnanceur = new Ordonnanceur(donnees, new Executant(List.of(plugins), Duration.ofSeconds(2)), 4)) {
            donnees.surChangement(new Donnees.Ecouteur() {
                @Override
                public void ajoutes(List<Donnees.Surveille> objets) {
                    ordonnanceur.ajouter(objets);
                }

                @Override
                public void retires(List<Donnees.Surveille> objets) {
                    ordonnanceur.retirer(objets);
                }
            });
            ordonnanceur.demarrer();
            attendre(() -> verifie(donnees, "a") && verifie(donnees, "b"), "a et b contrôlés");
            var avant = donnees.trouver("a", "").orElseThrow();
            donnees.appliquer(Partage.restreindre(complete, Set.of("a")::contains));
            assertEquals(avant, donnees.trouver("a", "").orElseThrow());
            Thread.sleep(300);
            long l1 = ((Number) avant.ligne().get("last_check")).longValue();
            Thread.sleep(1_500);
            assertNotEquals(l1, ((Number) avant.ligne().get("last_check")).longValue(), "a continue sans interruption");
        }
    }
}
