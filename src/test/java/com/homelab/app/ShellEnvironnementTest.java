package com.homelab.app;

import com.homelab.app.scheduler.run.executors.ShellEnvironnement;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Environnement et répertoire de travail d'un job SHELL. */
class ShellEnvironnementTest {

    private static Map<String, String> construire(Map<String, String> parent, List<String> heritees, Path dir,
                                                  Map<String, String> vars) {
        return ShellEnvironnement.construire(parent, heritees, dir, vars);
    }

    @Test
    void neTransmetQueLaListeBlancheEtLesVariablesDuRun() throws Exception {
        Map<String, String> parent = Map.of("PATH", "/usr/bin", "LANG", "fr_FR.UTF-8", "DB_PASSWORD", "change-me-prod",
                "KUBERNETES_SERVICE_HOST", "10.96.0.1", "SCHEDULER_SECURITY_ISSUER_URI", "https://x", "HOME", "/root");
        Map<String, String> env = construire(parent, List.of("PATH", "LANG", "LC_ALL", "TZ"), Path.of("/tmp/run-1"),
                Map.of("MA_VAR", "v", "CHAINE", "c"));

        assertThat(env).containsEntry("PATH", "/usr/bin").containsEntry("LANG", "fr_FR.UTF-8")
                .containsEntry("MA_VAR", "v").containsEntry("CHAINE", "c")
                .containsEntry("HOME", "/tmp/run-1").containsEntry("PWD", "/tmp/run-1");
        assertThat(env).doesNotContainKeys("DB_PASSWORD", "KUBERNETES_SERVICE_HOST", "SCHEDULER_SECURITY_ISSUER_URI", "LC_ALL", "TZ");
    }

    @Test
    void pathParDefautSiLeParentNenADeFini() throws Exception {
        Map<String, String> env = construire(Map.of(), List.of("PATH"), Path.of("/tmp/run-2"), Map.of());
        assertThat(env.get("PATH")).contains("/usr/bin");
    }

    @Test
    void repertoireParRunCreeEtSupprime() throws Exception {
        Path racine = Files.createTempDirectory("app0000-shell-test");
        Path dir = ShellEnvironnement.creerRepertoire(racine.toString(), 42L);
        assertThat(dir).startsWith(racine).isDirectory();
        assertThat(dir.getFileName().toString()).startsWith("run-42-");
        Files.writeString(dir.resolve("f.txt"), "x");
        ShellEnvironnement.supprimer(dir);
        assertThat(dir).doesNotExist();
        // jamais le répertoire racine lui-même (nom sans préfixe « run- »)
        ShellEnvironnement.supprimer(racine);
        assertThat(racine).exists();
        Files.delete(racine);
    }
}
