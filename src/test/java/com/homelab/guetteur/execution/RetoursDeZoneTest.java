package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.livestatus.Donnees;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Défauts trouvés en chargeant 100 000 contrôles par minute à travers des workers. */
class RetoursDeZoneTest {

    @TempDir
    Path racine;

    @Test
    void uneRafaleDeRetoursEstTraiteeParPeuDeFilsEtLeRetardCompteLAttente() throws Exception {
        var texte = new StringBuilder("""
                define command {
                    command_name c
                    command_line /p/c
                }
                define host {
                    host_name      loin
                    check_command  c
                    check_interval 0.5
                    poller_tag     dmz
                }
                """);
        for (int i = 0; i < 60; i++) {
            texte.append("define service {\n host_name loin\n service_description s").append(i)
                    .append("\n check_command c\n check_interval 0.01\n}\n");
        }
        Files.writeString(racine.resolve("a.cfg"), texte);
        var donnees = new Donnees(ChargeurConfiguration.charger(racine));
        var ensemble = new AtomicInteger();
        var maximum = new AtomicInteger();
        var traites = new AtomicInteger();
        var traitement = new Traitement(() -> 1000, List.of((cible, transition) -> {
            maximum.accumulateAndGet(ensemble.incrementAndGet(), Math::max);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ensemble.decrementAndGet();
            traites.incrementAndGet();
        }));
        var enAttente = new CopyOnWriteArrayList<CompletableFuture<ResultatControle>>();
        try (var ordonnanceur = new Ordonnanceur(donnees, new Executant(List.of(), Duration.ofSeconds(1)),
                traitement, 2)) {
            ordonnanceur.deporter((zone, arguments) -> {
                var attente = new CompletableFuture<ResultatControle>();
                enAttente.add(attente);
                return attente;
            });
            ordonnanceur.demarrer();
            attendre(() -> enAttente.size() >= 40);
            Thread.sleep(1000);
            var rafale = List.copyOf(enAttente);
            rafale.forEach(a -> a.complete(new ResultatControle(0, "ok", "", "", 1)));
            attendre(() -> traites.get() >= rafale.size());
            assertTrue(maximum.get() <= Ordonnanceur.RETOURS_PARALLELES,
                    "fils simultanés : " + maximum.get());
            long retard = ordonnanceur.bilan().retardP50Ms();
            assertTrue(retard >= 800, "retard annoncé : " + retard + " ms");
        }
    }

    private static void attendre(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < fin, "attente dépassée");
            Thread.sleep(10);
        }
    }
}
