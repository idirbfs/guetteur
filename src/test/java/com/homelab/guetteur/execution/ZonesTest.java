package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ZonesTest {

    @TempDir
    Path racine;

    private Donnees donnees;

    @BeforeEach
    void preparer() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c $HOSTADDRESS$
                }
                define host {
                    host_name          loin
                    address            10.0.0.1
                    check_command      c
                    poller_tag         dmz
                    check_interval     0.01
                    retry_interval     0.01
                    max_check_attempts 1
                }
                define service {
                    host_name           loin
                    service_description herite
                    check_command       c
                    check_interval      0.01
                    retry_interval      0.01
                    max_check_attempts  1
                }
                define host {
                    host_name     guetteur
                    check_command c
                    active_checks_enabled 0
                }
                define service {
                    host_name             guetteur
                    service_description   zone dmz
                    check_command         c
                    active_checks_enabled 0
                    max_check_attempts    1
                }
                """);
        donnees = new Donnees(ChargeurConfiguration.charger(racine));
    }

    private Donnees.Surveille cible(String hote, String service) {
        return donnees.trouver(hote, service).orElseThrow();
    }

    private static void attendre(BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < fin, "condition jamais remplie");
            Thread.sleep(20);
        }
    }

    @Test
    void leServiceHeriteLaZoneDeSonHote() {
        assertEquals("dmz", cible("loin", "").definition().options().zone());
        assertEquals("dmz", cible("loin", "herite").definition().options().zone());
        assertEquals("", cible("guetteur", "").definition().options().zone());
    }

    @Test
    void unControleDeZonePartAuxWorkersEtSansReponseLEtatNeChangePas() throws Exception {
        var demandes = new CopyOnWriteArrayList<String>();
        var repondre = new AtomicInteger();
        var ordonnanceur = new Ordonnanceur(donnees, new Executant(List.of(), Duration.ofSeconds(1)), 2);
        ordonnanceur.deporter((zone, arguments) -> {
            demandes.add(zone + " " + arguments);
            return CompletableFuture.completedFuture(
                    repondre.get() == 0 ? null : new ResultatControle(2, "loin cassé", "", "", 1));
        });
        try (ordonnanceur) {
            ordonnanceur.demarrer();
            attendre(() -> demandes.size() >= 4);
            assertEquals("dmz [/p/c, 10.0.0.1]", demandes.getFirst());
            assertEquals(0, cible("loin", "herite").ligne().get("has_been_checked"), "aucun résultat inventé");
            repondre.set(1);
            attendre(() -> Integer.valueOf(2).equals(cible("loin", "herite").ligne().get("state")));
        }
    }

    @Test
    void sansServeurDeWorkersUneZoneEstRefusee() {
        var ordonnanceur = new Ordonnanceur(donnees, new Executant(List.of(), Duration.ofSeconds(1)), 1);
        var erreur = assertThrows(ErreurConfiguration.class, ordonnanceur::demarrer);
        assertTrue(erreur.getMessage().contains("dmz"), erreur.getMessage());
    }

    @Test
    void unWorkerConnecteMaisMuetRendLesObjetsPerimes() {
        var horloge = new java.util.concurrent.atomic.AtomicLong(1000);
        var traitement = new Traitement(horloge::get, List.of());
        var surveillance = new SurveillanceZones(donnees, zone -> 2, traitement, "guetteur", horloge::get);
        traitement.appliquer(cible("loin", "herite"), new ResultatControle(0, "ok", "", "", 1));
        traitement.appliquer(cible("loin", ""), new ResultatControle(0, "ok", "", "", 1));
        surveillance.verifier();
        assertEquals(0, cible("guetteur", "zone dmz").ligne().get("state"));
        horloge.addAndGet(600);
        surveillance.verifier();
        assertTrue((double) cible("loin", "herite").ligne().get("staleness") > 1);
        assertEquals(1, cible("guetteur", "zone dmz").ligne().get("state"));
    }

    @Test
    void uneZoneSansTemoinEstRefusee() {
        var traitement = new Traitement(() -> 1000, List.of());
        var erreur = assertThrows(ErreurConfiguration.class,
                () -> new SurveillanceZones(donnees, zone -> 1, traitement, "", () -> 1000));
        assertTrue(erreur.getMessage().contains("zone dmz"), erreur.getMessage());
    }

    @Test
    void uneZoneSansWorkerEstPerimeeEtSonTemoinPasseCritique() {
        var presents = new AtomicInteger();
        var traitement = new Traitement(() -> 1000, List.of());
        var surveillance = new SurveillanceZones(donnees, zone -> presents.get(), traitement, "guetteur", () -> 1000);
        surveillance.verifier();
        assertEquals(2, cible("guetteur", "zone dmz").ligne().get("state"));
        assertTrue(cible("guetteur", "zone dmz").ligne().get("plugin_output").toString().contains("aucun worker"));
        assertTrue((double) cible("loin", "herite").ligne().get("staleness") > 1);
        presents.set(2);
        surveillance.verifier();
        assertEquals(0, cible("guetteur", "zone dmz").ligne().get("state"));
        assertTrue((double) cible("loin", "herite").ligne().get("staleness") > 1, "périmé jusqu'au résultat suivant");
        traitement.appliquer(cible("loin", "herite"), new ResultatControle(0, "ok", "", "", 1));
        assertEquals(0.0, cible("loin", "herite").ligne().get("staleness"));
    }
}
