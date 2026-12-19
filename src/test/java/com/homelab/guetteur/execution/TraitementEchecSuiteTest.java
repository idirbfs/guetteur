package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TraitementEchecSuiteTest {

    @TempDir
    Path configuration;

    @Test
    void unObservateurEnEchecEstSignaleSansArreterLeResultat() throws IOException {
        Files.writeString(configuration.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define host {
                    host_name alpha
                    check_command c
                }
                """);
        var donnees = new Donnees(ChargeurConfiguration.charger(configuration));
        var suivants = new AtomicInteger();
        Traitement.Observateur casse = (cible, t) -> {
            throw new IllegalStateException("base injoignable");
        };
        Traitement.Observateur sain = (cible, t) -> suivants.incrementAndGet();
        var traitement = new Traitement(() -> 0L, List.of(casse, sain));
        var echecs = new AtomicInteger();
        traitement.surEchecSuite(echecs::incrementAndGet);
        traitement.appliquer(donnees.trouver("alpha", null).orElseThrow(), new ResultatControle(0, "ok", "", "", 1));
        assertEquals(1, echecs.get());
        assertEquals(1, suivants.get(), "les observateurs suivants sont appelés");
    }
}
