package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.homelab.guetteur.config.ChargeurConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** La conception (section 9) : les communautés SNMP et les mots de passe ne figurent jamais dans ce que Livestatus expose. */
class SecretsTest {

    @TempDir
    Path racine;

    private Donnees donnees() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name check_snmp
                    command_line /p/check_snmp -C $ARG1$ -o $ARG2$
                }
                define command {
                    command_name check_ping
                    command_line /p/check_ping
                }
                define host {
                    host_name      routeur
                    check_command  check_snmp!communaute-secrete!1.3.6.1
                }
                define host {
                    host_name      nu
                    check_command  check_ping
                }
                define service {
                    host_name           routeur
                    service_description uptime
                    check_command       check_snmp!autre-secret!1.3.6.1.2
                }
                """);
        return new Donnees(ChargeurConfiguration.charger(racine));
    }

    private static List<List<Object>> interroger(Donnees donnees, String... lignes) {
        var requete = (Requete) Analyseur.analyser(List.of(lignes));
        return Executeur.executer(requete, donnees.table(requete.table()).orElseThrow()).lignes();
    }

    @Test
    void lesArgumentsDeLaCommandeNeSortentPasParLivestatus() throws IOException {
        var donnees = donnees();
        var hotes = interroger(donnees, "GET hosts", "Columns: name check_command");
        var services = interroger(donnees, "GET services", "Columns: description check_command host_check_command");
        assertEquals(List.of(List.of("routeur", "check_snmp!***!***"), List.of("nu", "check_ping")), hotes);
        assertEquals(List.of(List.of("uptime", "check_snmp!***!***", "check_snmp!***!***")), services);
        assertFalse((hotes.toString() + services).contains("secret"));
    }

    @Test
    void laTableDesCommandesNeDonneQueLeNom() throws IOException {
        var commandes = interroger(donnees(), "GET commands", "Columns: name line");
        assertFalse(commandes.toString().contains("secret"));
        assertFalse(commandes.toString().contains("$ARG"));
    }
}
