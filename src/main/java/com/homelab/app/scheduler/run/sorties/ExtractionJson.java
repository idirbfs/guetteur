package com.homelab.app.scheduler.run.sorties;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;

/** Extraction d'une valeur dans un JSON par un chemin simple : {@code a.b[0].c} (préfixe {@code $.} accepté). */
public final class ExtractionJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ExtractionJson() {
    }

    public static JsonNode lire(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Valeur au chemin donné : texte pour un scalaire, JSON compact pour un objet ou un tableau. Vide si le chemin ne
     * mène à rien ou si la valeur est {@code null}.
     */
    public static Optional<String> extraire(JsonNode racine, String chemin) {
        if (racine == null || chemin == null) {
            return Optional.empty();
        }
        String c = chemin.strip();
        if (c.startsWith("$")) {
            c = c.substring(1);
        }
        if (c.startsWith(".")) {
            c = c.substring(1);
        }
        JsonNode courant = racine;
        int i = 0;
        while (i < c.length() && courant != null) {
            char ch = c.charAt(i);
            if (ch == '.') {
                i++;
            } else if (ch == '[') {
                int fin = c.indexOf(']', i);
                if (fin < 0) {
                    return Optional.empty();
                }
                try {
                    courant = courant.get(Integer.parseInt(c.substring(i + 1, fin).strip()));
                } catch (NumberFormatException e) {
                    return Optional.empty();
                }
                i = fin + 1;
            } else {
                int fin = i;
                while (fin < c.length() && c.charAt(fin) != '.' && c.charAt(fin) != '[') {
                    fin++;
                }
                courant = courant.get(c.substring(i, fin));
                i = fin;
            }
        }
        if (courant == null || courant.isNull() || courant.isMissingNode()) {
            return Optional.empty();
        }
        return Optional.of(courant.isContainerNode() ? courant.toString() : courant.asText());
    }
}
