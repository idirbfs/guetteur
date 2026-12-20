package com.homelab.guetteur.metriques;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Ordonnanceur;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetriquesPrometheusTest {

    @TempDir
    Path configuration;

    private Donnees donnees;

    @BeforeEach
    void preparer() throws IOException {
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
                define service {
                    host_name alpha
                    service_description Disque "/"
                    check_command c
                }
                """);
        donnees = new Donnees(ChargeurConfiguration.charger(configuration));
    }

    private void maj(String service, Map<String, Object> valeurs) {
        donnees.trouver("alpha", service).orElseThrow().ligne().maj(valeurs);
    }

    private String texte() {
        return new MetriquesPrometheus(donnees, null).texte();
    }

    private void ok(String service, long dernierChangement) {
        maj(service, Map.of("has_been_checked", 1, "state", 0, "state_type", 1, "last_hard_state", 0,
                "last_state_change", dernierChangement, "execution_time", 0.01));
    }

    @Test
    void auDessusDuPlafondLesServicesOkAnciensNontPasDeSerieMaisLesPannesOui() {
        ok("Charge", 1_000_000_000L);
        maj("Disque \"/\"", Map.of("has_been_checked", 1, "state", 2, "state_type", 1, "last_hard_state", 2,
                "last_state_change", 1_000_000_000L, "execution_time", 0.25));
        String t = new MetriquesPrometheus(donnees, null).avecPlafond(1, java.time.Duration.ofHours(1)).texte();
        assertFalse(t.contains("guetteur_etat{hote=\"alpha\",service=\"Charge\"}"), t);
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"Disque \\\"/\\\"\"} 2\n"), t);
        assertTrue(t.contains("guetteur_series_omises 1\n"), t);
    }

    @Test
    void auDessusDuPlafondLesObjetsEnAttenteNeComptentQueLesJamaisControles() {
        ok("Charge", 1_000_000_000L);
        maj("Disque \"/\"", Map.of("has_been_checked", 1, "state", 2, "state_type", 1, "last_hard_state", 2,
                "last_state_change", 1_000_000_000L, "execution_time", 0.25));
        // l'hôte alpha n'a jamais été contrôlé : un seul objet en attente, et un OK ancien dont la série est omise
        String t = new MetriquesPrometheus(donnees, null).avecPlafond(1, java.time.Duration.ofHours(1)).texte();
        assertTrue(t.contains("guetteur_services_en_attente 1\n"), t);
        assertTrue(t.contains("guetteur_series_omises 1\n"), t);
    }

    @Test
    void auDessusDuPlafondUnServiceRevenuAOkRecemmentGardeSaSerie() {
        long maintenant = System.currentTimeMillis() / 1000;
        ok("Charge", maintenant - 60);
        maj("Disque \"/\"", Map.of("has_been_checked", 1, "state", 2, "state_type", 1, "last_hard_state", 2,
                "last_state_change", maintenant, "execution_time", 0.25));
        String t = new MetriquesPrometheus(donnees, null).avecPlafond(1, java.time.Duration.ofHours(1)).texte();
        assertTrue(t.contains("guetteur_panne{hote=\"alpha\",service=\"Charge\"} 0\n"), t);
        assertTrue(t.contains("guetteur_series_omises 0\n"), t);
    }

    @Test
    void auDessusDuPlafondLesOkRecentsSontBornesAuxPlusRecents() {
        // après un redémarrage ou un rechargement tous les objets sont « récents » : le plafond doit tout de même tenir
        long maintenant = System.currentTimeMillis() / 1000;
        maj("", Map.of("has_been_checked", 1, "state", 0, "state_type", 1, "last_hard_state", 0,
                "last_state_change", maintenant - 300, "execution_time", 0.01));
        ok("Charge", maintenant - 60);
        ok("Disque \"/\"", maintenant - 10);
        String t = new MetriquesPrometheus(donnees, null).avecPlafond(1, java.time.Duration.ofHours(1)).texte();
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"Disque \\\"/\\\"\"} 0\n"), t);
        assertFalse(t.contains("guetteur_etat{hote=\"alpha\",service=\"Charge\"}"), t);
        assertFalse(t.contains("guetteur_etat{hote=\"alpha\"} "), t);
        assertTrue(t.contains("guetteur_series_omises 2\n"), t);
    }

    @Test
    void sousLePlafondToutEstExporteEtRienNEstOmis() {
        ok("Charge", 1_000_000_000L);
        String t = new MetriquesPrometheus(donnees, null).avecPlafond(5, java.time.Duration.ofHours(1)).texte();
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"Charge\"} 0\n"), t);
        assertTrue(t.contains("guetteur_series_omises 0\n"), t);
    }

    @Test
    void unServiceJamaisControleNAPasDEtatMaisEstCompteEnAttente() {
        String t = texte();
        assertFalse(t.contains("guetteur_etat{hote=\"alpha\",service=\"Charge\"}"), t);
        assertTrue(t.contains("guetteur_services_en_attente 3"), t);
    }

    @Test
    void unServiceEnEchecHardEstUnePanne() {
        maj("Charge", Map.of("has_been_checked", 1, "state", 2, "state_type", 1, "last_hard_state", 2,
                "last_state_change", 1_800_000_000L, "execution_time", 0.25));
        String t = texte();
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"Charge\"} 2\n"), t);
        assertTrue(t.contains("guetteur_etat_hard{hote=\"alpha\",service=\"Charge\"} 2\n"), t);
        assertTrue(t.contains("guetteur_panne{hote=\"alpha\",service=\"Charge\"} 1\n"), t);
        assertTrue(t.contains("guetteur_dernier_changement_timestamp_seconds{hote=\"alpha\",service=\"Charge\"} 1800000000\n"), t);
        assertTrue(t.contains("guetteur_duree_controle_secondes{hote=\"alpha\",service=\"Charge\"} 0.25\n"), t);
        assertTrue(t.contains("guetteur_services_en_attente 2"), t);
    }

    @Test
    void unEchecSoftNEstPasUnePanne() {
        maj("Charge", Map.of("has_been_checked", 1, "state", 2, "state_type", 0, "last_hard_state", 0));
        String t = texte();
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"Charge\"} 2\n"), t);
        assertTrue(t.contains("guetteur_panne{hote=\"alpha\",service=\"Charge\"} 0\n"), t);
    }

    @Test
    void lAcquittementEtLArretPlanifieSontDesIndicateursSepares() {
        maj("Charge", Map.of("has_been_checked", 1, "state", 2, "last_hard_state", 2, "acknowledged", 1,
                "scheduled_downtime_depth", 1));
        String t = texte();
        assertTrue(t.contains("guetteur_acquitte{hote=\"alpha\",service=\"Charge\"} 1\n"), t);
        assertTrue(t.contains("guetteur_arret_planifie{hote=\"alpha\",service=\"Charge\"} 1\n"), t);
        assertFalse(t.contains("service=\"Disque"), "un service jamais contrôlé n'a aucune série : " + t);
    }

    @Test
    void lesEtiquettesProtegentGuillemetsAntiSlashEtSautsDeLigne() {
        maj("Disque \"/\"", Map.of("has_been_checked", 1, "state", 1, "last_hard_state", 1));
        String t = texte();
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"Disque \\\"/\\\"\"} 1\n"), t);
        assertEquals("a\\\\b\\\"c\\nd", MetriquesPrometheus.echapper("a\\b\"c\nd"));
    }

    @Test
    void unHoteSeDecritAvecUnServiceVide() {
        donnees.trouver("alpha", null).orElseThrow().ligne().maj(Map.of("has_been_checked", 1, "state", 1,
                "last_hard_state", 1));
        String t = texte();
        assertTrue(t.contains("guetteur_etat{hote=\"alpha\",service=\"\"} 1\n"), t);
        assertTrue(t.contains("guetteur_panne{hote=\"alpha\",service=\"\"} 1\n"), t);
    }

    @Test
    void lesMessagesKafkaPerdusSontUnCompteurQuandKafkaEstActif() {
        String avec = new MetriquesPrometheus(donnees, () -> 7L).texte();
        assertTrue(avec.contains("# TYPE guetteur_kafka_messages_perdus_total counter\n"), avec);
        assertTrue(avec.contains("guetteur_kafka_messages_perdus_total 7\n"), avec);
        assertFalse(texte().contains("guetteur_kafka_messages_perdus_total"));
    }

    @Test
    void chaqueMetriqueALEnteteHelpEtType() {
        maj("Charge", Map.of("has_been_checked", 1, "state", 0));
        String t = texte();
        for (String nom : new String[] {"guetteur_etat", "guetteur_etat_hard", "guetteur_panne", "guetteur_acquitte",
                "guetteur_arret_planifie", "guetteur_dernier_changement_timestamp_seconds",
                "guetteur_duree_controle_secondes", "guetteur_services_en_attente"}) {
            assertTrue(t.contains("# HELP " + nom + " "), nom);
            assertTrue(t.contains("# TYPE " + nom + " gauge\n"), nom);
        }
    }

    @Test
    void leNombreDObjetsEstCompteParType() {
        String t = texte();
        assertTrue(t.contains("# TYPE guetteur_objets gauge\n"), t);
        assertTrue(t.contains("guetteur_objets{type=\"hote\"} 1\n"), t);
        assertTrue(t.contains("guetteur_objets{type=\"service\"} 2\n"), t);
    }

    @Test
    void lActiviteDeLOrdonnanceurCumuleLesCompteursEtGardeLeDernierBilan() {
        var activite = new Activite();
        activite.ajouter(new Ordonnanceur.Bilan(10, 1, 2, 3, 5, 50, 20));
        activite.ajouter(new Ordonnanceur.Bilan(4, 0, 1, 7, 6, 80, 30));
        String t = new MetriquesPrometheus(donnees, null, activite).texte();
        assertTrue(t.contains("# TYPE guetteur_controles_executes_total counter\n"), t);
        assertTrue(t.contains("guetteur_controles_executes_total 14\n"), t);
        assertTrue(t.contains("guetteur_creneaux_sautes_total 1\n"), t);
        assertTrue(t.contains("guetteur_controles_sans_reponse_total 3\n"), t);
        assertTrue(t.contains("guetteur_controles_en_vol 7\n"), t);
        assertTrue(t.contains("guetteur_retard_lancement_secondes{quantile=\"0.5\"} 0.006\n"), t);
        assertTrue(t.contains("guetteur_retard_lancement_secondes{quantile=\"0.99\"} 0.08\n"), t);
        assertTrue(t.contains("guetteur_duree_moyenne_controle_secondes 0.03\n"), t);
    }

    @Test
    void sansActiviteLesMetriquesDeLOrdonnanceurSontAbsentes() {
        assertFalse(texte().contains("guetteur_controles_executes_total"));
    }

    @Test
    void laJvmExposeMemoireFilsRamasseMiettesEtDuree() {
        String t = texte();
        assertTrue(t.matches("(?s).*guetteur_jvm_heap_utilise_octets [1-9][0-9]*\n.*"), t);
        assertTrue(t.matches("(?s).*guetteur_jvm_heap_max_octets [1-9][0-9]*\n.*"), t);
        assertTrue(t.matches("(?s).*guetteur_jvm_fils [1-9][0-9]*\n.*"), t);
        assertTrue(t.contains("# TYPE guetteur_jvm_gc_secondes_total counter\n"), t);
        assertTrue(t.contains("guetteur_jvm_gc_secondes_total "), t);
        assertTrue(t.contains("# TYPE guetteur_jvm_demarrage_timestamp_seconds gauge\n"), t);
    }

    @Test
    void lesVerrousActifsDisentLequelEstDetenuParCeReplica() {
        var verrous = new java.util.LinkedHashMap<String, java.util.function.BooleanSupplier>();
        verrous.put("repartition", () -> true);
        verrous.put("secours", () -> false);
        String t = new MetriquesPrometheus(donnees, null).avecVerrous(verrous).texte();
        assertTrue(t.contains("# TYPE guetteur_verrou_detenu gauge\n"), t);
        assertTrue(t.contains("guetteur_verrou_detenu{verrou=\"repartition\"} 1\n"), t);
        assertTrue(t.contains("guetteur_verrou_detenu{verrou=\"secours\"} 0\n"), t);
    }

    @Test
    void sansVerrouActifAucuneSerieDeVerrou() {
        assertFalse(texte().contains("guetteur_verrou_detenu"));
    }

    @Test
    void leModeDePartageEtLIndiceDuReplicaSontUneSerieDInformation() {
        String t = new MetriquesPrometheus(donnees, null).avecPartage("statique", 1, 3).texte();
        assertTrue(t.contains("guetteur_partage_info{mode=\"statique\",indice=\"1\",total=\"3\"} 1\n"), t);
    }

    @Test
    void lesEchecsDEcritureDeLaSuiteSontUnCompteur() {
        var activite = new Activite();
        activite.echecSuite();
        activite.echecSuite();
        String t = new MetriquesPrometheus(donnees, null, activite).texte();
        assertTrue(t.contains("# TYPE guetteur_suites_en_echec_total counter\n"), t);
        assertTrue(t.contains("guetteur_suites_en_echec_total 2\n"), t);
    }

    @Test
    void ledernierControleDeChaqueObjetEstUneDate() {
        maj("Charge", Map.of("has_been_checked", 1, "state", 0, "last_check", 1_800_000_000L));
        String t = texte();
        assertTrue(t.contains("guetteur_dernier_controle_timestamp_seconds{hote=\"alpha\",service=\"Charge\"} 1800000000\n"), t);
    }

    @Test
    void leServeurRepondSurReadyAvecLaRaisonQuandLePodNEstPasPret() throws Exception {
        var prete = new java.util.concurrent.atomic.AtomicBoolean(false);
        var disponibilite = new Disponibilite(true, () -> 5, new Activite(), System::currentTimeMillis) {
            @Override
            public boolean prete() {
                return prete.get();
            }

            @Override
            public String raison() {
                return "0 résultat sur 3 attendus";
            }
        };
        try (var serveur = new ServeurMetriques(new MetriquesPrometheus(donnees, null), disponibilite)) {
            serveur.demarrer(new java.net.InetSocketAddress("127.0.0.1", 0));
            var non = (HttpURLConnection) URI.create("http://127.0.0.1:" + serveur.port() + "/ready").toURL()
                    .openConnection();
            assertEquals(503, non.getResponseCode());
            assertEquals("0 résultat sur 3 attendus\n", new String(non.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
            prete.set(true);
            var oui = (HttpURLConnection) URI.create("http://127.0.0.1:" + serveur.port() + "/ready").toURL()
                    .openConnection();
            assertEquals(200, oui.getResponseCode());
            assertEquals("pret\n", new String(oui.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void sansDisponibiliteReadyN_existePas() throws Exception {
        try (var serveur = new ServeurMetriques(new MetriquesPrometheus(donnees, null))) {
            serveur.demarrer(new java.net.InetSocketAddress("127.0.0.1", 0));
            var c = (HttpURLConnection) URI.create("http://127.0.0.1:" + serveur.port() + "/ready").toURL()
                    .openConnection();
            assertEquals(404, c.getResponseCode());
        }
    }

    @Test
    void leServeurRepondSurMetricsEnTexteEtRefuseLeReste() throws Exception {
        maj("Charge", Map.of("has_been_checked", 1, "state", 2, "last_hard_state", 2));
        try (var serveur = new ServeurMetriques(new MetriquesPrometheus(donnees, null))) {
            serveur.demarrer(new java.net.InetSocketAddress("127.0.0.1", 0));
            var ok = (HttpURLConnection) URI.create("http://127.0.0.1:" + serveur.port() + "/metrics").toURL()
                    .openConnection();
            assertEquals(200, ok.getResponseCode());
            assertEquals("text/plain; version=0.0.4; charset=utf-8", ok.getContentType());
            assertTrue(new String(ok.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .contains("guetteur_panne{hote=\"alpha\",service=\"Charge\"} 1"));
            var autre = (HttpURLConnection) URI.create("http://127.0.0.1:" + serveur.port() + "/autre").toURL()
                    .openConnection();
            assertEquals(404, autre.getResponseCode());
        }
    }
}
