package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.modele.Donnees;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.livestatus.CommandesExternes;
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

    private static final String DEUX_HOTES = BASE.replace("host_name     h\n    check_command c\n}",
            "host_name     h1\n    check_command c\n    _REPLICA      0\n}\n"
                    + "define host {\n    host_name     h2\n    check_command c\n    _REPLICA      1\n    PARENTS\n}");

    @Test
    void unParentAChevalEstRefuseSeulementAvecPlusieursReplicas() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), DEUX_HOTES.replace("PARENTS", "parents h1"));
        sortie.reset();
        assertEquals(0, Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8), 1));
        sortie.reset();
        assertEquals(1, Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8), 2));
        assertTrue(texte().contains("Configuration refusée") && texte().contains("h1") && texte().contains("h2"), texte());
    }

    @Test
    void unDecoupageValideEstAccepte() throws IOException {
        assertEquals(0, verifier(DEUX_HOTES.replace("PARENTS", "")));
        sortie.reset();
        assertEquals(0, Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8), 2));
        assertTrue(texte().contains("2 hôte(s)"), texte());
    }

    @Test
    void uneEtiquetteHorsBornesEstRefusee() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), DEUX_HOTES.replace("PARENTS", "").replace("_REPLICA      1", "_REPLICA      5"));
        sortie.reset();
        assertEquals(1, Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8), 2));
        assertTrue(texte().contains("h2") && texte().contains("« 5 »"), texte());
    }

    @Test
    void enModeDynamiqueUnParentSansEtiquetteEstAccepteCarLeChefGardeLesDeuxEnsemble() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), DEUX_HOTES.replace("PARENTS", "parents h1")
                .replace("    _REPLICA      0\n", "").replace("    _REPLICA      1\n", ""));
        assertEquals(0, Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8), 2, true));
    }

    @Test
    void enModeDynamiqueDeuxEtiquettesDifferentesDansUnGroupeSontRefusees() throws IOException {
        Files.writeString(racine.resolve("a.cfg"), DEUX_HOTES.replace("PARENTS", "parents h1"));
        sortie.reset();
        assertEquals(1, Verification.executer(racine, new PrintStream(sortie, true, StandardCharsets.UTF_8), 2, true));
        assertTrue(texte().contains("h1 et h2"), texte());
    }
}
