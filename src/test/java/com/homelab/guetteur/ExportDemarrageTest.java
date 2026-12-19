package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.export.ExportCsv;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;

class ExportDemarrageTest {

    @TempDir
    Path configuration;

    @TempDir
    Path sortie;

    private void configurer() throws IOException {
        Files.writeString(configuration.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define host {
                    host_name alpha
                    check_command c
                }
                define service {
                    host_name alpha
                    service_description Charge
                    check_command c
                }
                """);
    }

    private SpringApplicationBuilder application(String... reglages) {
        var tous = new java.util.ArrayList<>(java.util.List.of("guetteur.livestatus.port=0", "spring.main.banner-mode=off",
                "guetteur.configuration=" + configuration));
        tous.addAll(java.util.List.of(reglages));
        return new SpringApplicationBuilder(GuetteurApplication.class).properties(tous.toArray(String[]::new));
    }

    @Test
    void avecUnDossierLeFichierDesServicesEstEcritRegulierement() throws Exception {
        configurer();
        try (var contexte = application("guetteur.export.dossier=" + sortie, "guetteur.export.intervalle=1s").run()) {
            Path fichier = sortie.resolve("services.csv");
            for (int i = 0; i < 50 && !Files.exists(fichier); i++) {
                Thread.sleep(100);
            }
            assertTrue(Files.exists(fichier), "le fichier doit apparaître au bout d'une seconde environ");
            assertTrue(Files.readString(fichier).contains(",alpha,Charge,"));
        }
    }

    @Test
    void sansDossierRienNEstExporte() throws Exception {
        configurer();
        try (var contexte = application().run()) {
            assertNull(contexte.getBeanProvider(ExportCsv.class).getIfAvailable());
        }
        assertFalse(Files.list(sortie).findAny().isPresent());
    }
}
