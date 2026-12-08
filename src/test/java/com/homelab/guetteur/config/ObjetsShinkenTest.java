package com.homelab.guetteur.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ObjetsShinkenTest {

    @TempDir
    Path racine;

    private Configuration charger(String contenu) throws IOException {
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c -H $HOSTADDRESS$ -v $_HOSTSEUIL$ -w $_SERVICEPORT$
                }
                define command {
                    command_name h
                    command_line /p/h -H $HOSTADDRESS$ -v $_HOSTSEUIL$
                }
                define command {
                    command_name n
                    command_line /p/n $CONTACTEMAIL$
                }
                """ + contenu);
        return ChargeurConfiguration.charger(racine);
    }

    private static final String MONDE = """
            define timeperiod {
                timeperiod_name bureau
                alias           Heures de bureau
                monday          09:00-12:00,14:00-18:00
                2026-12-25      00:00-00:00
            }
            define contact {
                contact_name  alice
                email         alice@example.test
                service_notification_commands n
                host_notification_commands    n
                service_notification_options  c,r
            }
            define contact {
                contact_name  bob
                contactgroups nuit
            }
            define contactgroup {
                contactgroup_name jour
                alias             Équipe de jour
                members           alice
            }
            define contactgroup {
                contactgroup_name nuit
            }
            define hostgroup {
                hostgroup_name web
                alias          Serveurs web
                members        w1
            }
            define host {
                name           base
                check_command  h
                contact_groups jour
                hostgroups     tous
                _SEUIL         5
                register       0
            }
            define hostgroup {
                hostgroup_name tous
            }
            define host {
                use        base
                host_name  w1
                _PORT      1
            }
            define host {
                use            base
                host_name      w2
                hostgroups     +web
                contact_groups +nuit
                parents        w1
                notification_interval 15
                check_period   bureau
            }
            define servicegroup {
                servicegroup_name http
                members           w1,site
            }
            define service {
                hostgroup_name      web
                service_description site
                check_command       c
                _PORT               80
                servicegroups       http
            }
            """;

    @Test
    void groupesContactsEtHeritage() throws IOException {
        var c = charger(MONDE);
        var w2 = c.hotes().stream().filter(h -> h.hote().equals("w2")).findFirst().orElseThrow();
        assertEquals(Set.of("tous", "web"), w2.options().groupes());
        assertEquals(Set.of("jour", "nuit"), w2.options().groupesContacts());
        assertEquals(List.of("w1"), w2.options().parents());
        assertEquals(Map.of("SEUIL", "5"), w2.options().variables());
        assertEquals("bureau", w2.options().periodeControle());
        assertEquals(List.of("w1", "w2"), c.groupesHotes().get("web").membres());
        assertEquals(List.of("w1", "w2"), c.groupesHotes().get("tous").membres());
        assertEquals(List.of("alice"), c.groupesContacts().get("jour").membres());
        assertEquals(List.of("bob"), c.groupesContacts().get("nuit").membres());

        assertEquals(2, c.services().size(), "un service par hôte du groupe");
        var site = c.services().stream().filter(s -> s.hote().equals("w2")).findFirst().orElseThrow();
        assertEquals(List.of("/p/c", "-H", "w2", "-v", "5", "-w", "80"), site.arguments());
        // héritage implicite depuis l'hôte
        assertEquals(Set.of("jour", "nuit"), site.options().groupesContacts());
        assertEquals(Duration.ofMinutes(15), site.options().intervalleNotification());
        assertEquals(List.of("w1\nsite", "w2\nsite"), c.groupesServices().get("http").membres());
        assertEquals(Set.of('c', 'r'), c.contacts().get("alice").optionsService());
        assertEquals(List.of("n"), c.contacts().get("alice").commandesService());
        assertEquals(List.of("/p/n", "$CONTACTEMAIL$"), c.commandes().get("n"));
    }

    @Test
    void periodeHoraire() throws IOException {
        var bureau = charger(MONDE).periodes().get("bureau");
        assertTrue(bureau.contient(LocalDateTime.parse("2026-12-07T09:00")));   // lundi
        assertFalse(bureau.contient(LocalDateTime.parse("2026-12-07T12:30")));
        assertFalse(bureau.contient(LocalDateTime.parse("2026-12-08T10:00")));  // mardi : aucune plage
        assertFalse(bureau.contient(LocalDateTime.parse("2026-12-25T10:00")));  // exception : fermé
        assertTrue(charger(MONDE).periodes().get("24x7").contient(LocalDateTime.parse("2026-12-25T23:59")));
    }

    @Test
    void referencesInconnuesEtFormesNonGereesRefusees() throws IOException {
        for (String[] cas : new String[][] {
                {"define host {\n host_name h\n check_command h!x\n _SEUIL 1\n contacts personne\n}\n", "personne"},
                {"define host {\n host_name h\n check_command h\n _SEUIL 1\n parents nulle\n}\n", "nulle"},
                {"define service {\n host_name !h\n service_description s\n check_command c\n}\n", "!h"},
                {"define timeperiod {\n timeperiod_name p\n monday 3 09:00-10:00\n}\n", "monday 3"},
                {"define host {\n host_name h\n check_command h\n _SEUIL 1\n check_period jamais\n}\n", "jamais"},
                {"define contact {\n contact_name x\n service_notification_commands absente\n}\n", "absente"}}) {
            var e = assertThrows(ErreurConfiguration.class, () -> charger(cas[0]), cas[1]);
            assertTrue(e.getMessage().contains(cas[1]), e.getMessage());
        }
    }
}
