package com.homelab.guetteur.versionnee;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Écrit un ensemble de lots en répertoire de {@code .cfg} : ce que lit {@code ChargeurConfiguration}. */
public class Materialiseur {

    private final DepotVersions depot;

    public Materialiseur(DepotVersions depot) {
        this.depot = depot;
    }

    /** Écrit {@code <destination>/<application>/<chemin>} pour chaque fichier de chaque lot, et rien d'autre. */
    public void ecrire(Map<String, Lot> ensemble, Path destination) {
        Path base = destination.toAbsolutePath().normalize();
        ensemble.forEach((application, lot) -> lot.fichiers().forEach((chemin, version) -> {
            Path fichier = base.resolve(application).resolve(chemin).normalize();
            if (!fichier.startsWith(base.resolve(application))) {
                throw new IllegalArgumentException("chemin hors du dossier de l'application : " + application + "/" + chemin);
            }
            try {
                Files.createDirectories(fichier.getParent());
                Files.writeString(fichier, depot.contenu(version).regenerer(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException("écriture impossible : " + fichier, e);
            }
        }));
    }
}
