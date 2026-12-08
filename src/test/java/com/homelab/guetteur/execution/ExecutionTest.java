package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExecutionTest {

    @TempDir
    Path plugins;

    private String plugin(String nom, String corps) throws IOException {
        Path script = plugins.resolve(nom);
        Files.writeString(script, "#!/bin/sh\n" + corps + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script.toString();
    }

    private Executant executant() {
        return new Executant(List.of(plugins), Duration.ofMillis(500));
    }

    @Test
    void codeSortieEtMesures() throws IOException {
        var r = executant().executer(List.of(plugin("p", "echo 'DISQUE WARNING | libre=3%'; echo detail; exit 1")));
        assertEquals(1, r.code());
        assertEquals("DISQUE WARNING", r.sortie());
        assertEquals("libre=3%", r.mesures());
        assertEquals("detail", r.suite());
    }

    @Test
    void argumentsJamaisInterpretesParUnShell() throws IOException {
        var r = executant().executer(List.of(plugin("p", "echo \"$1\""), "; echo injecte $(id)"));
        assertEquals("; echo injecte $(id)", r.sortie());
    }

    @Test
    void codeHorsBornesDelaiDepasseEtPluginInterdit() throws IOException {
        assertEquals(3, executant().executer(List.of(plugin("sept", "exit 7"))).code());
        long debut = System.nanoTime();
        var lent = executant().executer(List.of(plugin("lent", "sleep 30; echo trop tard")));
        assertEquals(2, lent.code());
        assertTrue(lent.sortie().contains("délai dépassé"));
        assertTrue(System.nanoTime() - debut < Duration.ofSeconds(5).toNanos());
        var interdit = executant().executer(List.of(plugins + "/../../bin/ls"));
        assertEquals(3, interdit.code());
        assertTrue(interdit.sortie().contains("non autorisé"));
        assertEquals(3, executant().executer(List.of(plugins + "/absent")).code());
    }

    @Test
    void etatsSoftPuisHardEtRetablissement() {
        Map<String, Object> etat = new java.util.HashMap<>(Map.of("state", 0, "state_type", 1, "current_attempt", 1,
                "max_check_attempts", 3, "has_been_checked", 1));
        var ko = new ResultatControle(2, "KO", "", "", 5);
        etat.putAll(Etats.suivant(etat, ko, false, 100));
        assertEquals(List.of(2, 0, 1), List.of(etat.get("state"), etat.get("state_type"), etat.get("current_attempt")));
        etat.putAll(Etats.suivant(etat, ko, false, 101));
        etat.putAll(Etats.suivant(etat, ko, false, 102));
        assertEquals(List.of(1, 3, 102L),
                List.of(etat.get("state_type"), etat.get("current_attempt"), etat.get("last_hard_state_change")));
        etat.putAll(Etats.suivant(etat, new ResultatControle(0, "OK", "", "", 5), false, 103));
        assertEquals(List.of(0, 1, 1), List.of(etat.get("state"), etat.get("state_type"), etat.get("current_attempt")));
        // un hôte en WARNING reste UP, en CRITICAL il est DOWN
        assertEquals(0, Etats.suivant(etat, new ResultatControle(1, "", "", "", 1), true, 1).get("state"));
        assertEquals(1, Etats.suivant(etat, ko, true, 1).get("state"));
    }

    @Test
    void ordonnanceurExecuteEtLivestatusVoitLesEtats() throws Exception {
        String ok = plugin("ok", "echo UP");
        String ko = plugin("ko", "echo CASSE; exit 2");
        var rapide = Duration.ofMillis(200);
        var donnees = new Donnees(new Configuration(
                List.of(new Configuration.Supervise("h", null, "h", "127.0.0.1", "ok", List.of(ok), rapide, rapide, 1)),
                List.of(new Configuration.Supervise("h", "s", "h", "127.0.0.1", "ko", List.of(ko), rapide, rapide, 1))));
        var hotes = donnees.table("hosts").orElseThrow().lignes();
        var services = donnees.table("services").orElseThrow().lignes();
        assertEquals(1, hotes.getFirst().get("num_services_pending"));
        try (var ordonnanceur = new Ordonnanceur(donnees, executant(), 2)) {
            ordonnanceur.demarrer();
            Thread.sleep(1200);
            var bilan = ordonnanceur.bilan();
            assertTrue(bilan.executes() >= 6, bilan.toString());
        }
        assertEquals("CASSE", services.getFirst().get("plugin_output"));
        assertEquals("UP", services.getFirst().get("host_plugin_output"));
        assertEquals("h", services.getFirst().get("host_name"));
        assertEquals(1, hotes.getFirst().get("num_services_crit"));
        assertEquals(0, hotes.getFirst().get("num_services_pending"));
        assertEquals(1, services.getFirst().get("host_num_services_crit"));
    }
}
