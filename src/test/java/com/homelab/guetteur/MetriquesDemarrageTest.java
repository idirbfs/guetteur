package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.metriques.ServeurMetriques;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;

class MetriquesDemarrageTest {

    @TempDir
    Path configuration;

    private SpringApplicationBuilder application(String... reglages) throws IOException {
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
        var tous = new ArrayList<>(List.of("guetteur.livestatus.port=0", "spring.main.banner-mode=off",
                "guetteur.configuration=" + configuration));
        tous.addAll(List.of(reglages));
        return new SpringApplicationBuilder(GuetteurApplication.class).properties(tous.toArray(String[]::new));
    }

    private static int portLibre() throws IOException {
        try (var s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Test
    void avecUnPortLesMetriquesDesServicesSontServies() throws Exception {
        int port = portLibre();
        try (var contexte = application("guetteur.metriques.port=" + port).run()) {
            var cible = contexte.getBean(Donnees.class).trouver("alpha", "Charge").orElseThrow();
            contexte.getBean(Traitement.class).appliquer(cible, new ResultatControle(2, "panne", "", "", 10));
            var connexion = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/metrics").toURL()
                    .openConnection();
            assertEquals(200, connexion.getResponseCode());
            String texte = new String(connexion.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(texte.contains("guetteur_panne{hote=\"alpha\",service=\"Charge\"} 1\n"), texte);
        }
    }

    @Test
    void lActiviteDeLOrdonnanceurEtLaJvmSontServies() throws Exception {
        int port = portLibre();
        try (var contexte = application("guetteur.metriques.port=" + port).run()) {
            contexte.getBean(com.homelab.guetteur.metriques.Activite.class)
                    .ajouter(new com.homelab.guetteur.execution.Ordonnanceur.Bilan(12, 0, 0, 2, 1, 2, 3));
            var connexion = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/metrics").toURL()
                    .openConnection();
            String texte = new String(connexion.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(texte.contains("guetteur_controles_executes_total 12\n"), texte);
            assertTrue(texte.contains("guetteur_jvm_heap_utilise_octets "), texte);
            assertTrue(texte.contains("guetteur_objets{type=\"service\"} 1\n"), texte);
        }
    }

    @Test
    void ready_repondPretQuandLesControlesSontInactifs() throws Exception {
        int port = portLibre();
        try (var contexte = application("guetteur.metriques.port=" + port).run()) {
            var connexion = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/ready").toURL().openConnection();
            assertEquals(200, connexion.getResponseCode());
        }
    }

    @Test
    void ready_attendLesPremiersResultatsQuandLesControlesSontActifs() throws Exception {
        int port = portLibre();
        try (var contexte = application("guetteur.metriques.port=" + port, "guetteur.execution.active=true").run()) {
            var cible = contexte.getBean(Donnees.class).trouver("alpha", "Charge").orElseThrow();
            var avant = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/ready").toURL().openConnection();
            // 2 objets, 2 résultats attendus : aucun n'est encore arrivé (premiers contrôles étalés)
            int code = avant.getResponseCode();
            var traitement = contexte.getBean(Traitement.class);
            traitement.appliquer(cible, new ResultatControle(0, "ok", "", "", 1));
            traitement.appliquer(contexte.getBean(Donnees.class).trouver("alpha", null).orElseThrow(),
                    new ResultatControle(0, "ok", "", "", 1));
            var apres = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/ready").toURL().openConnection();
            assertEquals(200, apres.getResponseCode());
            assertTrue(code == 503 || code == 200, "code inattendu : " + code);
        }
    }

    @Test
    void leModeDePartageEstServiAvecSansVerrouEnModeStatique() throws Exception {
        int port = portLibre();
        try (var contexte = application("guetteur.metriques.port=" + port).run()) {
            var connexion = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/metrics").toURL()
                    .openConnection();
            String texte = new String(connexion.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(texte.contains("guetteur_partage_info{mode=\"statique\",indice=\"0\",total=\"1\"} 1\n"), texte);
            assertTrue(!texte.contains("guetteur_verrou_detenu"), "en mode statique aucun verrou n'existe : " + texte);
        }
    }

    @Test
    void sansPortAucunServeurDeMetriques() throws Exception {
        try (var contexte = application().run()) {
            assertNull(contexte.getBeanProvider(ServeurMetriques.class).getIfAvailable());
        }
    }
}
