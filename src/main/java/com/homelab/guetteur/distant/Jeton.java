package com.homelab.guetteur.distant;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Un worker connu : son nom, sa zone et l'empreinte SHA-256 de son jeton. Le jeton n'est pas conservé. */
public record Jeton(String nom, String zone, String empreinte) {

    public static Jeton de(String nom, String zone, String jeton) {
        return new Jeton(nom, zone, empreinte(jeton));
    }

    /** Fichier : une ligne {@code nom;zone;empreinte} par worker ; {@code #} commente. */
    public static List<Jeton> lire(Path fichier) {
        try {
            return Files.readAllLines(fichier).stream().map(String::strip)
                    .filter(l -> !l.isEmpty() && !l.startsWith("#")).map(l -> {
                        String[] champs = l.split(";");
                        if (champs.length != 3 || !champs[2].matches("[0-9a-f]{64}")) {
                            throw new IllegalArgumentException(
                                    "jeton de worker illisible (nom;zone;empreinte) : " + champs[0]);
                        }
                        return new Jeton(champs[0], champs[1], champs[2]);
                    }).toList();
        } catch (IOException e) {
            throw new UncheckedIOException("fichier des jetons illisible : " + fichier, e);
        }
    }

    boolean accepte(String jeton) {
        return MessageDigest.isEqual(empreinte.getBytes(StandardCharsets.US_ASCII),
                empreinte(jeton).getBytes(StandardCharsets.US_ASCII));
    }

    private static String empreinte(String jeton) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(jeton.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
