package com.homelab.guetteur;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.alerte.Oscillations;
import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Défauts trouvés par la relecture indépendante. */
class RelectureTest {

    private static final String HOTE = """
            define command {
                command_name c
                command_line /p/c
            }
            define host {
                host_name     h
                check_command c
            }
            """;

    @TempDir
    Path racine;

    private String script(String nom, String corps) throws IOException {
        Path script = Files.writeString(racine.resolve(nom), "#!/bin/sh\n" + corps + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script.toString();
    }

    private com.homelab.guetteur.config.Configuration charger(String texte) throws IOException {
        Files.writeString(racine.resolve("a.cfg"), texte);
        return ChargeurConfiguration.charger(racine);
    }

    @Test
    void unePeriodeHeriteeGardeSesJours() throws IOException {
        var periodes = charger(HOTE + """
                define timeperiod {
                    name            ouvre
                    timeperiod_name ouvre
                    tuesday         09:00-18:00
                }
                define timeperiod {
                    use             ouvre
                    timeperiod_name copie
                }
                """).periodes();
        assertTrue(periodes.get("copie").contient(LocalDateTime.parse("2026-12-08T10:00")));
    }

    @Test
    void unEnfantQuiGardeLaSortieNeRetientPasLeControle() throws IOException {
        var executant = new Executant(List.of(racine), Duration.ofSeconds(1));
        String plugin = script("enfant", "sleep 31.4159 &\necho OK");
        long debut = System.nanoTime();
        var resultat = executant.executer(List.of(plugin));
        assertTrue(System.nanoTime() - debut < Duration.ofSeconds(5).toNanos());
        assertEquals(0, resultat.code());
        assertEquals("OK", resultat.sortie());
        assertTrue(ProcessHandle.allProcesses().map(p -> p.info().commandLine().orElse(""))
                .noneMatch(l -> l.endsWith("31.4159")), "l'enfant est tué avec son groupe");
    }

    @Test
    void unControleInterrompuNeDonneAucunResultat() throws Exception {
        var executant = new Executant(List.of(racine), Duration.ofSeconds(20));
        String plugin = script("lent", "sleep 10");
        var recu = new AtomicReference<Object>("rien");
        var fil = Thread.ofPlatform().start(() -> recu.set(executant.executer(List.of(plugin))));
        Thread.sleep(300);
        fil.interrupt();
        fil.join(Duration.ofSeconds(5));
        assertNull(recu.get());
    }

    @Test
    void uneOscillationNonRejouableEstOublieeAuRedemarrage() throws IOException {
        var donnees = new Donnees(charger(HOTE));
        var hote = donnees.trouver("h", "").orElseThrow();
        hote.ligne().maj(Map.of("is_flapping", 1));
        new Oscillations(donnees, (c, t) -> { });
        assertEquals(0, hote.ligne().get("is_flapping"));
    }

    @Test
    void unContactEnLectureSeuleLEstAussiPourThruk() throws IOException {
        var donnees = new Donnees(charger(HOTE + """
                define contact {
                    contact_name        lecteur
                    can_submit_commands 0
                }
                """));
        var table = donnees.table("contacts").orElseThrow();
        assertEquals(0, table.lignes().getFirst().get("can_submit_commands"));
    }

    @Test
    void uneDirectiveQuiNeSeraitPasAppliqueeEstRefusee() throws IOException {
        String dependance = HOTE + """
                define host {
                    host_name     g
                    check_command c
                }
                define hostdependency {
                    host_name           h
                    dependent_host_name g
                    inherits_parent     %s
                }
                """;
        charger(dependance.formatted("0"));
        var erreur = assertThrows(ErreurConfiguration.class, () -> charger(dependance.formatted("1")));
        assertTrue(erreur.getMessage().contains("inherits_parent"));
    }

    @Test
    void leNotificateurDEssaiNEcritQueDansUnJournalDeNotifications() throws Exception {
        String script = Path.of("scripts/plugins/notifier-fichier").toAbsolutePath().toString();
        var autre = racine.resolve(".profile");
        var executant = new Executant(List.of(Path.of(script).getParent()), Duration.ofSeconds(5));
        assertNotEquals(0, executant.executer(List.of(script, autre.toString(), "x")).code());
        assertTrue(Files.notExists(autre));
        ResultatControle ecrit = executant.executer(
                List.of(script, racine.resolve("notifications.log").toString(), "x"));
        assertEquals(0, ecrit.code(), ecrit.sortie());
    }
}
