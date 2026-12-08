package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.suivi.CommandesExternes;
import com.homelab.guetteur.suivi.Journal;
import com.homelab.guetteur.suivi.Suivi;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VerificationTest {

    private static final String BASE = """
            define command {
                command_name c
                command_line /p/c
            }
            define command {
                command_name prevenir
                command_line /p/n $CONTACTEMAIL$
            }
            define contact {
                contact_name                  a
                service_notification_commands prevenir
            }
            define host {
                host_name     h
                check_command c
            }
            """;

    @TempDir
    Path racine;

    private final ByteArrayOutputStream sortie = new ByteArrayOutputStream();

    private int verifier(String configuration) throws IOException {
        Files.writeString(racine.resolve("a.cfg"), configuration);
        sortie.reset();
        return Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8));
    }

    private String texte() {
        return sortie.toString(StandardCharsets.UTF_8);
    }

    @Test
    void uneConfigurationValideEstAcceptee() throws IOException {
        assertEquals(0, verifier(BASE));
        assertTrue(texte().contains("1 hôte(s), 0 service(s)"), texte());
    }

    @Test
    void uneDirectiveInconnueEstNommee() throws IOException {
        assertEquals(1, verifier(BASE.replace("check_command c", "check_command c\n    directive_inconnue 1")));
        assertTrue(texte().contains("directive_inconnue"), texte());
    }

    @Test
    void uneMacroDeNotificationInconnueEstRefusee() throws IOException {
        assertEquals(1, verifier(BASE.replace("$CONTACTEMAIL$", "$INEXISTANTE$")));
        assertTrue(texte().contains("INEXISTANTE"), texte());
    }

    @Test
    void thrukPeutDemanderLeRedemarrage() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), BASE);
        var donnees = new Donnees(ChargeurConfiguration.charger(racine));
        var base = Base.memoire();
        var journal = new Journal(base, donnees, () -> 1);
        var commandes = new CommandesExternes(donnees, new Suivi(base, donnees, () -> 1, journal), journal,
                new Traitement(() -> 1, List.of()), (cible, quand, force) -> { });
        var demandes = new AtomicInteger();
        commandes.surRedemarrage(demandes::incrementAndGet);
        commandes.executer("[1] RESTART_PROGRAM");
        commandes.executer("[1] RESTART_PROCESS");
        assertEquals(2, demandes.get());
    }
}
