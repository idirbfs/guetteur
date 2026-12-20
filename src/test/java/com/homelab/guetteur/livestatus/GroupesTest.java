package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Donnees;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.homelab.guetteur.config.ChargeurConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GroupesTest {

    @TempDir
    Path racine;

    private Donnees donnees() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define timeperiod {
                    timeperiod_name lundi
                    monday 00:00-24:00
                }
                define contactgroup {
                    contactgroup_name equipe
                    alias             Équipe
                }
                define contact {
                    contact_name  alice
                    email         alice@example.test
                    contactgroups equipe
                }
                define hostgroup {
                    hostgroup_name web
                    alias          Web
                }
                define host {
                    host_name      a
                    check_command  c
                    hostgroups     web
                    contact_groups equipe
                    _COMMUNAUTE    secrete
                }
                define host {
                    host_name     b
                    check_command c
                    hostgroups    web
                    parents       a
                    check_period  lundi
                }
                define servicegroup {
                    servicegroup_name sites
                }
                define service {
                    host_name           a,b
                    service_description site
                    check_command       c
                    servicegroups       sites
                }
                """);
        return new Donnees(ChargeurConfiguration.charger(racine));
    }

    private static List<List<Object>> interroger(Donnees donnees, String... lignes) {
        var requete = (Requete) Analyseur.analyser(List.of(lignes));
        return Executeur.executer(requete, donnees.table(requete.table()).orElseThrow()).lignes();
    }

    @Test
    void compteursDesGroupes() throws IOException {
        var donnees = donnees();
        donnees.trouver("a", "").orElseThrow().ligne().maj(Map.of("has_been_checked", 1, "state", 1));
        donnees.trouver("a", "site").orElseThrow().ligne()
                .maj(Map.of("has_been_checked", 1, "state", 2, "state_type", 1));
        assertEquals(List.of(List.of("web", List.of("a", "b"), 2, 1, 1, 2, 1, 1, 1, 2, 1)),
                interroger(donnees, "GET hostgroups", "Columns: name members num_hosts num_hosts_down num_hosts_pending"
                        + " num_services num_services_crit num_services_pending num_services_hard_crit"
                        + " worst_service_state worst_host_state"));
        assertEquals(List.of(List.of("sites", List.of(List.of("a", "site"), List.of("b", "site")), 2, 1)),
                interroger(donnees, "GET servicegroups", "Columns: name members num_services num_services_crit"));
        assertEquals(List.of(List.of("a"), List.of("b")),
                interroger(donnees, "GET hosts", "Columns: name", "Filter: groups >= web"));
        assertEquals(List.of(List.of("b")),
                interroger(donnees, "GET services", "Columns: host_name", "Filter: host_parents >= a"));
    }

    @Test
    void contactsPeriodesEtAucuneVariablePersonnalisee() throws IOException {
        var donnees = donnees();
        assertEquals(List.of(List.of("alice", "alice@example.test", List.of("equipe"))),
                interroger(donnees, "GET contacts", "Columns: name email groups"));
        assertEquals(List.of(List.of("equipe", List.of("alice"))),
                interroger(donnees, "GET contactgroups", "Columns: name members"));
        assertEquals(List.of(List.of(List.of("alice"), List.of("equipe"), List.of("b"), Map.of())),
                interroger(donnees, "GET hosts", "Columns: contacts contact_groups childs custom_variables",
                        "Filter: name = a"));
        donnees.actualiserPeriodes(LocalDateTime.parse("2026-12-08T10:00"));
        assertEquals(List.of(List.of("a", 1), List.of("b", 0)),
                interroger(donnees, "GET hosts", "Columns: name in_check_period"));
        assertEquals(List.of(List.of("lundi", 0)),
                interroger(donnees, "GET timeperiods", "Columns: name in", "Filter: name = lundi"));
    }
}
