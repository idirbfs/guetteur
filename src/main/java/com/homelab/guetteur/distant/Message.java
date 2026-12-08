package com.homelab.guetteur.distant;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.homelab.guetteur.execution.ResultatControle;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** Un message par ligne JSON. Types : bonjour, bienvenue, controle, resultat, vivant. */
@JsonInclude(JsonInclude.Include.NON_NULL)
record Message(String type, Long id, String nom, String jeton, Integer places, Long delaiMs, List<String> arguments,
        ResultatControle resultat) {

    /** Au-delà, la connexion est coupée : un pair ne doit pas pouvoir remplir la mémoire. */
    private static final int LIGNE_MAX = 256 * 1024;

    static Message bonjour(String nom, String jeton, int places) {
        return new Message("bonjour", null, nom, jeton, places, null, null, null);
    }

    static Message bienvenue(long delaiMs) {
        return new Message("bienvenue", null, null, null, null, delaiMs, null, null);
    }

    static Message controle(long id, List<String> arguments) {
        return new Message("controle", id, null, null, null, null, arguments, null);
    }

    static Message resultat(long id, ResultatControle resultat) {
        return new Message("resultat", id, null, null, null, null, null, resultat);
    }

    static Message vivant() {
        return new Message("vivant", null, null, null, null, null, null, null);
    }

    void ecrire(OutputStream sortie) throws IOException {
        byte[] octets = (JsonMapper.shared().writeValueAsString(this) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (sortie) {
            sortie.write(octets);
            sortie.flush();
        }
    }

    /** Null à la fin du flux. */
    static Message lire(InputStream entree) throws IOException {
        var ligne = new java.io.ByteArrayOutputStream();
        for (int octet = entree.read(); octet != '\n'; octet = entree.read()) {
            if (octet < 0) {
                return null;
            }
            if (ligne.size() >= LIGNE_MAX) {
                throw new IOException("message trop long");
            }
            ligne.write(octet);
        }
        try {
            return JsonMapper.shared().readValue(ligne.toByteArray(), Message.class);
        } catch (RuntimeException e) {
            throw new IOException("message illisible", e);
        }
    }
}
