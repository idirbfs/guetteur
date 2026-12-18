package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.versionnee.DepotVersions;
import com.homelab.guetteur.versionnee.Statut;
import com.homelab.guetteur.versionnee.Suiveur;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class VersionneeDemarrageTest {

    @TempDir
    Path racine;

    @TempDir
    Path locale;

    private static final String CONFIGURATION = """
            define command {
                command_name c
                command_line /p/c
            }
            define host {
                host_name alpha
                check_command c
            }
            """;

    private ConfigurableApplicationContext demarrer(String... reglages) {
        var propriete = new ArrayList<>(List.of("guetteur.livestatus.port=0", "spring.main.banner-mode=off"));
        propriete.addAll(List.of(reglages));
        return new SpringApplicationBuilder(GuetteurApplication.class).properties(propriete.toArray(String[]::new)).run();
    }

    private static String baseEnMemoire() {
        return "jdbc:h2:mem:versionnee-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    }

    @Test
    void demarrerAvecUneRacineChargeLesHotesDuNAS() throws IOException {
        Files.createDirectories(racine.resolve("web"));
        Files.writeString(racine.resolve("web/h.cfg"), CONFIGURATION);
        try (var contexte = demarrer("guetteur.versionnee.racine=" + racine, "guetteur.versionnee.locale=" + locale,
                "guetteur.base.url=" + baseEnMemoire(), "guetteur.base.utilisateur=sa")) {
            var noms = contexte.getBean(Donnees.class).surveilles().stream().map(s -> s.definition().hote()).toList();
            assertEquals(List.of("alpha"), noms);
            assertTrue(Files.exists(contexte.getBean(Suiveur.class).courant().resolve("web/h.cfg")));
            var depot = contexte.getBean(DepotVersions.class);
            assertEquals(Statut.ACTIF, depot.lots("web").get(0).statut());
        }
    }

    @Test
    void sansBaseLeDemarrageEstRefuseAvecUnMessage() throws IOException {
        Files.createDirectories(racine.resolve("web"));
        Files.writeString(racine.resolve("web/h.cfg"), CONFIGURATION);
        var erreur = assertThrows(RuntimeException.class,
                () -> demarrer("guetteur.versionnee.racine=" + racine, "guetteur.versionnee.locale=" + locale).close());
        Throwable cause = erreur;
        var messages = new StringBuilder();
        while (cause != null) {
            messages.append(cause.getMessage()).append('\n');
            cause = cause.getCause();
        }
        assertTrue(messages.toString().contains("guetteur.base.url"), messages.toString());
    }

    @Test
    void sansRacineRienNeChange() {
        try (var contexte = demarrer()) {
            assertNull(contexte.getBeanProvider(Suiveur.class).getIfAvailable());
            assertNull(contexte.getBeanProvider(DepotVersions.class).getIfAvailable());
        }
    }
}
