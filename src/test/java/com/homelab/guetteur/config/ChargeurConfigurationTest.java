package com.homelab.guetteur.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChargeurConfigurationTest {

    @TempDir
    Path racine;

    private void ecrire(String chemin, String contenu) throws IOException {
        Path fichier = racine.resolve(chemin);
        Files.createDirectories(fichier.getParent());
        Files.writeString(fichier, contenu);
    }

    private void base() throws IOException {
        ecrire("communs/commandes.cfg", """
                $USER1$=/usr/lib/nagios/plugins
                define command {
                    command_name check_ping
                    command_line $USER1$/check_ping -H $HOSTADDRESS$ -w $ARG1$ -n "$HOSTNAME$ : $SERVICEDESC$"
                }
                define host {
                    name modele-hote
                    check_command check_ping!1
                    max_check_attempts 5
                    register 0
                }
                define service {
                    name modele-service
                    check_interval 2   ; en minutes
                    retry_interval 0.5
                    register 0
                }
                """);
    }

    @Test
    void dossierParApplicationHeritageEtMacros() throws IOException {
        base();
        ecrire("applications/paie/hosts.cfg", """
                define host {
                    use modele-hote
                    host_name paie-01
                    address 127.0.0.9
                }
                """);
        ecrire("applications/paie/services.cfg", """
                # commentaire
                define service {
                    use                 modele-service
                    host_name           paie-01
                    service_description ping rapide
                    check_command       check_ping!100,20%
                }
                """);
        var configuration = ChargeurConfiguration.charger(racine);
        var hote = configuration.hotes().getFirst();
        assertEquals(5, hote.essaisMax());
        var service = configuration.services().getFirst();
        assertEquals(List.of("/usr/lib/nagios/plugins/check_ping", "-H", "127.0.0.9", "-w", "100,20%", "-n",
                "paie-01 : ping rapide"), service.arguments());
        assertEquals(Duration.ofSeconds(120), service.intervalle());
        assertEquals(Duration.ofSeconds(30), service.reessai());
        assertEquals(3, service.essaisMax());
    }

    @Test
    void uneValeurNAjouteJamaisDArgument() throws IOException {
        base();
        ecrire("a/hosts.cfg", "define host {\n use modele-hote\n host_name h\n address 127.0.0.1 -x; rm\n}\n");
        var arguments = ChargeurConfiguration.charger(racine).hotes().getFirst().arguments();
        assertEquals("127.0.0.1 -x", arguments.get(2));
    }

    @Test
    void directiveInconnueNommeeAvecSonFichier() throws IOException {
        base();
        ecrire("a/hosts.cfg", "define host {\n host_name h\n bp_rule 1\n}\n");
        var e = assertThrows(ErreurConfiguration.class, () -> ChargeurConfiguration.charger(racine));
        assertTrue(e.getMessage().contains("bp_rule"), e.getMessage());
        assertTrue(e.getMessage().contains("hosts.cfg:3"), e.getMessage());
    }

    @Test
    void typeInconnuCommandeAvecShellEtModeleAbsentRefuses() throws IOException {
        ecrire("a.cfg", "define serviceescalation {\n}\n");
        assertThrows(ErreurConfiguration.class, () -> ChargeurConfiguration.charger(racine));
        ecrire("a.cfg", "define command {\n command_name c\n command_line /bin/x | grep y\n}\n");
        assertTrue(assertThrows(ErreurConfiguration.class, () -> ChargeurConfiguration.charger(racine))
                .getMessage().contains("shell"));
        ecrire("a.cfg", "define host {\n use absent\n host_name h\n}\n");
        assertTrue(assertThrows(ErreurConfiguration.class, () -> ChargeurConfiguration.charger(racine))
                .getMessage().contains("absent"));
    }

    @Test
    void serviceSurHoteInconnuOuDoublonRefuse() throws IOException {
        base();
        ecrire("s.cfg", "define service {\n host_name nulle-part\n service_description s\n check_command check_ping!1\n}\n");
        assertThrows(ErreurConfiguration.class, () -> ChargeurConfiguration.charger(racine));
        ecrire("s.cfg", "define host {\n use modele-hote\n host_name h\n}\ndefine host {\n use modele-hote\n host_name h\n}\n");
        assertThrows(ErreurConfiguration.class, () -> ChargeurConfiguration.charger(racine));
    }
}
