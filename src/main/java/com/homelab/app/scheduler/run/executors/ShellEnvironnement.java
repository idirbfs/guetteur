package com.homelab.app.scheduler.run.executors;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Environnement et répertoire de travail d'un job SHELL. Le processus n'hérite PAS de l'environnement du pod (qui porte
 * {@code DB_PASSWORD}, les Secrets injectés, {@code KUBERNETES_*}, les jetons) : il reçoit une liste blanche minimale
 * ({@code scheduler.shell.variables-heritees}), {@code HOME} et {@code PWD} pointant le répertoire de travail du run, puis
 * les variables de l'application et de la chaîne. Le répertoire de travail est un sous-répertoire propre au run, supprimé
 * à la fin : ce n'est pas une prison (le shell reste lié aux droits de l'utilisateur du pod), seulement un point de
 * départ isolé qui évite de travailler dans le répertoire de l'application.
 */
public final class ShellEnvironnement {

    private static final String PATH_PAR_DEFAUT = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin";

    private ShellEnvironnement() {
    }

    /** Environnement final : liste blanche prélevée sur {@code parent}, puis {@code HOME}/{@code PWD}, puis les variables. */
    public static Map<String, String> construire(Map<String, String> parent, Collection<String> heritees, Path repertoire,
                                          Map<String, String> variables) {
        Map<String, String> env = new LinkedHashMap<>();
        for (String nom : heritees) {
            String valeur = parent.get(nom.trim());
            if (valeur != null && !nom.isBlank()) {
                env.put(nom.trim(), valeur);
            }
        }
        env.putIfAbsent("PATH", PATH_PAR_DEFAUT);
        env.put("HOME", repertoire.toString());
        env.put("PWD", repertoire.toString());
        env.putAll(variables);
        return env;
    }

    /**
     * Crée le répertoire de travail du run sous {@code racine} (vide : répertoire temporaire de la JVM). Si la création est
     * impossible (système de fichiers en lecture seule), repli sur le répertoire temporaire lui-même.
     */
    public static Path creerRepertoire(String racine, Long runId) {
        Path base = Path.of(racine == null || racine.isBlank() ? System.getProperty("java.io.tmpdir") : racine);
        try {
            Files.createDirectories(base);
            return Files.createTempDirectory(base, "run-" + runId + "-");
        } catch (IOException | RuntimeException e) {
            return Path.of(System.getProperty("java.io.tmpdir"));
        }
    }

    /** Supprime le répertoire du run (au mieux) ; jamais le répertoire temporaire de repli. */
    public static void supprimer(Path repertoire) {
        if (repertoire == null || !repertoire.getFileName().toString().startsWith("run-")) {
            return;
        }
        try (var flux = Files.walk(repertoire)) {
            flux.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException | RuntimeException e) {
            // nettoyage au mieux
        }
    }
}
