package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** AuthUser : Thruk l'ajoute pour un utilisateur qui n'est pas administrateur. */
class DroitsTest {

    @TempDir
    Path racine;

    private Donnees donnees() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define contact {
                    contact_name alice
                }
                define contact {
                    contact_name bob
                }
                define hostgroup {
                    hostgroup_name tous
                }
                define hostgroup {
                    hostgroup_name a-seul
                }
                define host {
                    host_name     ha
                    check_command c
                    contacts      alice
                    hostgroups    tous,a-seul
                }
                define host {
                    host_name     hb
                    check_command c
                    contacts      bob
                    hostgroups    tous
                }
                define service {
                    host_name           ha
                    service_description sa
                    check_command       c
                    contacts            bob
                }
                define service {
                    host_name           hb
                    service_description sb
                    check_command       c
                }
                """);
        var donnees = new Donnees(ChargeurConfiguration.charger(racine));
        donnees.fournir("comments", p -> List.of(donnees.annexe("comments", Map.of("id", 1), "ha", ""),
                donnees.annexe("comments", Map.of("id", 2), "hb", "sb")));
        return donnees;
    }

    private String demander(ServeurLivestatus serveur, String requete) throws IOException {
        try (var s = new Socket("127.0.0.1", serveur.port())) {
            s.getOutputStream().write((requete + "\n\n").getBytes(StandardCharsets.UTF_8));
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    @Test
    void unContactNeVoitQueSesObjets() throws IOException {
        try (var serveur = new ServeurLivestatus(new InetSocketAddress("127.0.0.1", 0), donnees(),
                Duration.ofSeconds(5))) {
            assertEquals("ha", demander(serveur, "GET hosts\nColumns: name\nAuthUser: alice"));
            // contact de l'hôte : tous ses services ; contact d'un service : ce service, pas l'hôte
            assertEquals("sa", demander(serveur, "GET services\nColumns: description\nAuthUser: alice"));
            assertEquals("sa\nsb", demander(serveur, "GET services\nColumns: description\nAuthUser: bob"));
            assertEquals("a-seul", demander(serveur, "GET hostgroups\nColumns: name\nAuthUser: alice"));
            assertEquals("1", demander(serveur, "GET comments\nColumns: id\nAuthUser: alice"));
            assertEquals("2", demander(serveur, "GET comments\nColumns: id\nAuthUser: bob"));
            assertEquals("1", demander(serveur, "GET hosts\nStats: state >= 0\nAuthUser: alice"));
            assertEquals("alice", demander(serveur, "GET contacts\nColumns: name\nAuthUser: alice"));
            assertEquals("", demander(serveur, "GET hosts\nColumns: name\nAuthUser: inconnu"));
            assertEquals("", demander(serveur, "GET hosts\nColumns: name\nAuthUser:"));
            assertTrue(demander(serveur, "GET status\nColumns: program_start\nAuthUser: alice").length() > 3);
            assertEquals("ha\nhb", demander(serveur, "GET hosts\nColumns: name"));
        }
    }
}
