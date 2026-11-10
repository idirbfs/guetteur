package com.homelab.app.scheduler.run.fichiers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Confinement de tout accès au système de fichiers LOCAL du pod à une racine configurée
 * ({@code scheduler.sftp.local-root} / {@code scheduler.filewatch.local-root}).
 *
 * <p>Un chemin demandé par un job est refusé AVANT tout accès si : il est vide ou contient un caractère NUL ;
 * un de ses segments est {@code ..} (même s'il reste dans la racine : aucune ambiguïté) ; il est absolu et hors
 * de la racine ; lui-même ou un de ses répertoires existants est un lien symbolique dont la cible sort de la racine
 * (ou n'existe pas). Un lien symbolique qui reste dans la racine est accepté.
 *
 * <p>Limite : le contrôle précède l'accès (pas de verrou) ; un processus qui écrit dans la racine pourrait y créer un
 * lien entre les deux. La racine est donc un volume dédié à l'ordonnanceur, sans écriture par des tiers non fiables.
 */
public final class CheminsLocaux {

    private final Path racineConfiguree;
    private final Path racineReelle;

    private CheminsLocaux(Path racineConfiguree, Path racineReelle) {
        this.racineConfiguree = racineConfiguree;
        this.racineReelle = racineReelle;
    }

    /**
     * @param racine valeur de la propriété {@code local-root}
     * @throws IllegalArgumentException racine vide, inexistante, non répertoire, ou la racine du système de fichiers
     */
    public static CheminsLocaux ouvrir(String racine) {
        if (racine == null || racine.isBlank()) {
            throw new IllegalArgumentException(
                    "Accès local refusé : aucune racine configurée (scheduler.sftp.local-root / scheduler.filewatch.local-root)");
        }
        try {
            Path configuree = Path.of(racine.trim()).toAbsolutePath().normalize();
            Path reelle = configuree.toRealPath();
            if (!Files.isDirectory(reelle)) {
                throw new IllegalArgumentException("Racine locale invalide (répertoire attendu) : local-root");
            }
            if (reelle.getNameCount() == 0) {
                throw new IllegalArgumentException("Racine locale trop large (la racine du système de fichiers est interdite) : local-root");
            }
            return new CheminsLocaux(configuree, reelle);
        } catch (IOException | InvalidPathException e) {
            throw new IllegalArgumentException("Racine locale inaccessible : local-root");
        }
    }

    /** Racine réelle (liens résolus). */
    public Path racine() {
        return racineReelle;
    }

    /**
     * Résout un chemin demandé par un job en chemin sous la racine réelle.
     *
     * @throws IllegalArgumentException chemin refusé (message sans valeur de secret ni chemin hors racine du pod)
     */
    public Path resoudre(String demande) {
        if (demande == null || demande.isBlank()) {
            throw new IllegalArgumentException("Chemin local vide");
        }
        if (demande.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Chemin local refusé (caractère NUL) : " + visible(demande));
        }
        for (String segment : demande.split("[/\\\\]")) {
            if (segment.equals("..")) {
                throw new IllegalArgumentException("Chemin local refusé (« .. » interdit) : " + demande);
            }
        }
        Path relatif;
        try {
            Path brut = Path.of(demande);
            if (brut.isAbsolute()) {
                Path normal = brut.normalize();
                if (normal.startsWith(racineConfiguree)) {
                    relatif = racineConfiguree.relativize(normal);
                } else if (normal.startsWith(racineReelle)) {
                    relatif = racineReelle.relativize(normal);
                } else {
                    throw new IllegalArgumentException("Chemin local hors de la racine autorisée : " + demande);
                }
            } else {
                relatif = brut;
            }
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Chemin local invalide : " + visible(demande));
        }
        Path cible = racineReelle.resolve(relatif).normalize();
        if (!cible.startsWith(racineReelle)) {
            throw new IllegalArgumentException("Chemin local hors de la racine autorisée : " + demande);
        }
        verifierLiens(cible, demande);
        return cible;
    }

    /** Le plus profond élément EXISTANT du chemin (lien compris) ne doit pas mener hors de la racine. */
    private void verifierLiens(Path cible, String demande) {
        Path existant = cible;
        while (existant != null && existant.startsWith(racineReelle)
                && !Files.exists(existant, LinkOption.NOFOLLOW_LINKS)) {
            existant = existant.getParent();
        }
        if (existant == null || !existant.startsWith(racineReelle)) {
            return; // seule la racine (existante) est au-dessus : rien d'autre à contrôler
        }
        try {
            Path reel = existant.toRealPath();
            if (!reel.startsWith(racineReelle)) {
                throw new IllegalArgumentException("Chemin local refusé (lien symbolique sortant de la racine) : " + demande);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Chemin local refusé (lien symbolique non résolu) : " + demande);
        }
    }

    private static String visible(String texte) {
        return texte.replace('\0', '?');
    }
}
