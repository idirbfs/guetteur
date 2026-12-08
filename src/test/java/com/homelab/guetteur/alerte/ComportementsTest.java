package com.homelab.guetteur.alerte;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ComportementsTest {

    @TempDir
    Path racine;

    private final AtomicLong horloge = new AtomicLong(1_000);
    private final List<String> annonces = new ArrayList<>();
    private Donnees donnees;
    private Dependances dependances;
    private Traitement traitement;

    @BeforeEach
    void preparer() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define host {
                    host_name          routeur
                    check_command      c
                    max_check_attempts 1
                }
                define host {
                    host_name          serveur
                    check_command      c
                    parents            routeur
                    max_check_attempts 1
                }
                define service {
                    host_name           serveur
                    service_description base
                    check_command       c
                    max_check_attempts  1
                }
                define service {
                    host_name           serveur
                    service_description appli
                    check_command       c
                }
                define service {
                    host_name           serveur
                    service_description recu
                    check_command       c
                    active_checks_enabled 0
                    check_freshness     1
                    freshness_threshold 120
                }
                define servicedependency {
                    host_name                     serveur
                    service_description           base
                    dependent_host_name           serveur
                    dependent_service_description appli
                    execution_failure_criteria    c
                    notification_failure_criteria w,c
                }
                """);
        donnees = new Donnees(ChargeurConfiguration.charger(racine));
        dependances = new Dependances(donnees);
        var oscillations = new Oscillations(donnees, (cible, type) -> annonces.add(type));
        traitement = new Traitement(horloge::get, List.of(oscillations));
        traitement.injoignableSi(dependances::injoignable);
    }

    private Donnees.Surveille cible(String hote, String service) {
        return donnees.trouver(hote, service).orElseThrow();
    }

    private void resultat(String hote, String service, int code) {
        horloge.addAndGet(60);
        traitement.appliquer(cible(hote, service), new ResultatControle(code, "x", "", "", 1));
    }

    @Test
    void derriereUnParentEnPanneUnHoteEstInjoignable() {
        resultat("serveur", "", 2);
        assertEquals(1, cible("serveur", "").ligne().get("state"), "parent encore inconnu : DOWN");
        resultat("routeur", "", 2);
        resultat("serveur", "", 2);
        assertEquals(2, cible("serveur", "").ligne().get("state"));
        assertEquals(1, cible("routeur", "").ligne().get("state"));
    }

    @Test
    void uneDependanceSuspendControleEtNotification() {
        var appli = cible("serveur", "appli");
        assertFalse(dependances.bloqueControle(appli));
        resultat("serveur", "base", 1);
        assertFalse(dependances.bloqueControle(appli));
        assertTrue(dependances.bloqueNotification(appli));
        resultat("serveur", "base", 2);
        assertTrue(dependances.bloqueControle(appli));
        assertFalse(dependances.bloqueControle(cible("serveur", "base")));
    }

    @Test
    void unServiceQuiOscilleEstSignalePuisCalme() {
        var service = cible("serveur", "base").ligne();
        for (int i = 0; i < 21; i++) {
            resultat("serveur", "base", i % 2 == 0 ? 0 : 2);
        }
        assertEquals(1, service.get("is_flapping"));
        assertTrue((double) service.get("percent_state_change") > 90);
        assertEquals(List.of("FLAPPINGSTART"), annonces);
        for (int i = 0; i < 21; i++) {
            resultat("serveur", "base", 0);
        }
        assertEquals(0, service.get("is_flapping"));
        assertEquals(List.of("FLAPPINGSTART", "FLAPPINGSTOP"), annonces);
        cible("serveur", "base").ligne().maj(Map.of("flap_detection_enabled", 0));
        for (int i = 0; i < 21; i++) {
            resultat("serveur", "base", i % 2 == 0 ? 0 : 2);
        }
        assertEquals(0, service.get("is_flapping"));
    }

    @Test
    void unResultatPassifPerimeDeclencheUnControle() {
        var relances = new ArrayList<String>();
        var fraicheur = new Fraicheur(donnees, (c, quand, force) -> relances.add(c.definition().service() + " " + force),
                horloge::get);
        horloge.addAndGet(100);
        fraicheur.verifier();
        assertEquals(List.of(), relances);
        horloge.addAndGet(30);
        fraicheur.verifier();
        assertEquals(List.of("recu true"), relances);
        resultat("serveur", "recu", 0);
        fraicheur.verifier();
        assertEquals(1, relances.size());
    }
}
