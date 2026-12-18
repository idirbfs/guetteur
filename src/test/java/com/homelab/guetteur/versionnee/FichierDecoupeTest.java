package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.ErreurConfiguration;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FichierDecoupeTest {

    private static final String ORIGINAL = """
            # commentaire
            ; autre commentaire
            $USER1$=/usr/lib/nagios/plugins
            define command {
                command_name check_ping
                command_line $USER1$/check_ping -H $HOSTADDRESS$ -w $ARG1$
            }
            define host {
                name modele-hote
                check_command check_ping!1
                max_check_attempts 5
                register 0
            }
            define host {
                use modele-hote
                host_name srv1
                address 10.0.0.1
                check_interval 5 ; vérif
                notes
                alias a\\;b
            }
            define service {
                use modele-service
                host_name srv1
                service_description ping
                check_command check_ping!2
            }
            define service {
                name modele-service
                max_check_attempts 3
                register 0
            }
            """;

    @TempDir
    Path racine;

    @Test
    void decouperLitObjetsEtRessources() {
        var f = FichierDecoupe.decouper(ORIGINAL);
        assertEquals(Map.of("$USER1$", "/usr/lib/nagios/plugins"), f.ressources());
        assertEquals(5, f.objets().size());
        var hote = f.objets().get(2);
        assertEquals("host", hote.type());
        assertEquals("5", hote.directives().get("check_interval"));
        assertEquals("", hote.directives().get("notes"));
        assertEquals("a\\;b", hote.directives().get("alias"));
    }

    @Test
    void regenererPuisDecouperRedonneLeMemeContenu() {
        var f = FichierDecoupe.decouper(ORIGINAL);
        assertEquals(f, FichierDecoupe.decouper(f.regenerer()));
    }

    @Test
    void leChargeurDonneLaMemeConfigurationSurLeTexteOriginalEtRegenere() throws IOException {
        Path a = Files.createDirectories(racine.resolve("a"));
        Path b = Files.createDirectories(racine.resolve("b"));
        Files.writeString(a.resolve("x.cfg"), ORIGINAL);
        Files.writeString(b.resolve("x.cfg"), FichierDecoupe.decouper(ORIGINAL).regenerer());
        assertEquals(ChargeurConfiguration.charger(a), ChargeurConfiguration.charger(b));
    }

    @Test
    void uneDefinitionNonFermeeEstRefusee() {
        assertThrows(ErreurConfiguration.class, () -> FichierDecoupe.decouper("define host {\n  name x\n"));
    }

    @Test
    void uneLigneHorsDefinitionEstRefusee() {
        assertThrows(ErreurConfiguration.class, () -> FichierDecoupe.decouper("n_importe quoi\n"));
    }
}
