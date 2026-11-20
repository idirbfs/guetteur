package com.homelab.app.agent;

import com.homelab.app.web.RequeteInvalide;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Jetons d'authentification des agents : 32 octets aléatoires ({@link SecureRandom}) en base64url sans remplissage.
 * Seule l'empreinte SHA-256 (hexadécimale) est stockée ; la comparaison se fait toujours par empreinte, jamais sur le
 * jeton en clair, qui n'est rendu qu'une seule fois (création, régénération).
 */
public final class Jetons {

    private static final SecureRandom ALEA = new SecureRandom();
    private static final int OCTETS = 32;

    private Jetons() {
    }

    /** Nouveau jeton aléatoire (43 caractères {@code A-Za-z0-9_-}). */
    public static String nouveau() {
        byte[] octets = new byte[OCTETS];
        ALEA.nextBytes(octets);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(octets);
    }

    /** Empreinte SHA-256 du jeton, en hexadécimal minuscule (64 caractères). */
    public static String empreinte(String jeton) {
        if (jeton == null) {
            throw new RequeteInvalide("Jeton absent");
        }
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(jeton.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponible", e);
        }
    }
}
