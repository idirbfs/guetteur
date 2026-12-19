package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
                    max_check_attempts 1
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
    void avecUnDossierChaqueControleEstJournalise() throws Exception {
        configurer();
        try (var contexte = application("guetteur.export.dossier=" + sortie, "guetteur.export.intervalle=1h").run()) {
            var cible = contexte.getBean(com.homelab.guetteur.livestatus.Donnees.class).trouver("alpha", "Charge")
                    .orElseThrow();
            var traitement = contexte.getBean(com.homelab.guetteur.execution.Traitement.class);
            traitement.appliquer(cible, new com.homelab.guetteur.execution.ResultatControle(2, "panne", "", "", 10));
            traitement.appliquer(cible, new com.homelab.guetteur.execution.ResultatControle(0, "revenu", "", "", 10));
            // l'écriture se fait par un fil dédié, en lot : on attend les deux lignes
            String texte = "";
            for (int i = 0; i < 50 && !texte.contains("CONTRE_ALARME"); i++) {
                Thread.sleep(100);
                try (var fichiers = Files.list(sortie)) {
                    var journal = fichiers.filter(p -> p.getFileName().toString().startsWith("controles-")).findFirst();
                    texte = journal.isPresent() ? Files.readString(journal.get()) : "";
                }
            }
            assertTrue(texte.contains(",alpha,Charge,CRITICAL,HARD,1/1,ALARME,panne,"), texte);
            assertTrue(texte.contains(",alpha,Charge,OK,HARD,1/1,CONTRE_ALARME,revenu,"), texte);
        }
    }

    @Test
    void avecKafkaInjoignableLesControlesNeSontPasRalentis() throws Exception {
        configurer();
        try (var contexte = application("guetteur.kafka.serveurs=127.0.0.1:9").run()) {
            var kafka = contexte.getBean(com.homelab.guetteur.export.KafkaControles.class);
            var cible = contexte.getBean(com.homelab.guetteur.livestatus.Donnees.class).trouver("alpha", "Charge")
                    .orElseThrow();
            var traitement = contexte.getBean(com.homelab.guetteur.execution.Traitement.class);
            long debut = System.nanoTime();
            traitement.appliquer(cible, new com.homelab.guetteur.execution.ResultatControle(2, "panne", "", "", 10));
            assertTrue(System.nanoTime() - debut < 1_000_000_000L, "l'envoi Kafka doit rester hors du contrôle");
            assertNotNull(kafka);
        }
    }

    @Test
    void unBrokerKafkaIntrouvableNEmpecheJamaisLeDemarrage() throws Exception {
        configurer();
        try (var contexte = application("guetteur.kafka.serveurs=introuvable.invalide:9092").run()) {
            var cible = contexte.getBean(com.homelab.guetteur.livestatus.Donnees.class).trouver("alpha", "Charge")
                    .orElseThrow();
            contexte.getBean(com.homelab.guetteur.execution.Traitement.class)
                    .appliquer(cible, new com.homelab.guetteur.execution.ResultatControle(2, "panne", "", "", 10));
            assertNotNull(contexte.getBean(com.homelab.guetteur.export.KafkaControles.class));
        }
    }

    @Test
    void sansServeursKafkaRienNEstPublie() throws Exception {
        configurer();
        try (var contexte = application().run()) {
            assertNull(contexte.getBeanProvider(com.homelab.guetteur.export.KafkaControles.class).getIfAvailable());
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
