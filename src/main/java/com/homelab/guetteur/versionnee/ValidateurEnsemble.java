package com.homelab.guetteur.versionnee;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

/** Valide un ensemble en l'écrivant dans un répertoire temporaire que vérifie la fonction donnée (la vérification de Guetteur). */
public class ValidateurEnsemble implements ValidationEnsemble {

    private final Materialiseur materialiseur;
    private final Function<Path, Optional<String>> verifierRepertoire;

    public ValidateurEnsemble(Materialiseur materialiseur, Function<Path, Optional<String>> verifierRepertoire) {
        this.materialiseur = materialiseur;
        this.verifierRepertoire = verifierRepertoire;
    }

    @Override
    public Optional<String> refus(Map<String, Lot> ensemble) {
        Path temporaire;
        try {
            temporaire = Files.createTempDirectory("guetteur-validation");  // NOSONAR S5443 : createTempDirectory crée un répertoire rwx------
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            materialiseur.ecrire(ensemble, temporaire);
            return verifierRepertoire.apply(temporaire);
        } finally {
            supprimer(temporaire);
        }
    }

    private static void supprimer(Path dossier) {
        try (Stream<Path> chemins = Files.walk(dossier)) {
            chemins.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            // un répertoire temporaire resté en place ne change rien au résultat
        }
    }
}
