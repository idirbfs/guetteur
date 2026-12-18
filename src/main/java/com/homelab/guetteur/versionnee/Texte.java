package com.homelab.guetteur.versionnee;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Normalisation d'un fichier de configuration et empreinte du texte normalisé. */
public final class Texte {

    private Texte() {
    }

    /**
     * Fins de ligne unifiées en {@code \n}, espaces de fin de ligne retirés, lignes vides retirées. L'indentation en
     * tête est conservée. Chaque ligne se termine par {@code \n} ; un texte sans ligne donne la chaîne vide.
     */
    public static String normaliser(String texte) {
        var sortie = new StringBuilder();
        for (String ligne : texte.split("\r\n|\r|\n")) {
            String nette = ligne.stripTrailing();
            if (!nette.isEmpty()) {
                sortie.append(nette).append('\n');
            }
        }
        return sortie.toString();
    }

    /** SHA-256 du texte (UTF-8), en 64 hexadécimaux minuscules. */
    public static String empreinte(String normalise) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(normalise.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
