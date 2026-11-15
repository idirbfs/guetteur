package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;

/**
 * Porte logique d'une chaîne (job de type GATE) : combine l'état de ses prérequis. Chaque lien entrant est « vrai » ou
 * « faux » selon sa condition (succès, échec, toujours) ; la porte est vraie (DONE_OK) ou fausse (SKIPPED : la production
 * n'est pas en échec, les étapes en aval en « succès » sont sautées, celles en « échec » sont déclenchées).
 *
 * <ul>
 *   <li>ET : toutes les entrées vraies ; OU : au moins une ;</li>
 *   <li>XOR : exactement une ; XAND (XNOR) : toutes vraies ou toutes fausses ;</li>
 *   <li>NON : l'inverse de son unique entrée.</li>
 * </ul>
 * Payload : {@code {"operateur":"OU"}}. Sans DOM ni base : pur.
 */
public final class PorteLogique {

    public enum Operateur { ET, OU, XOR, XAND, NON }

    private static final ObjectMapper JSON = new ObjectMapper();

    private PorteLogique() {
    }

    public static boolean evaluer(Operateur op, List<Boolean> entrees) {
        long vraies = entrees.stream().filter(Boolean::booleanValue).count();
        int n = entrees.size();
        return switch (op) {
            case ET -> n > 0 && vraies == n;
            case OU -> vraies > 0;
            case XOR -> vraies == 1;
            case XAND -> n > 0 && (vraies == 0 || vraies == n);
            case NON -> n == 1 && vraies == 0;
        };
    }

    /** Opérateur du payload ; {@link IllegalArgumentException} (message en français) si le payload est invalide. */
    public static Operateur lire(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Le payload d'une porte logique est obligatoire ({\"operateur\":\"ET|OU|XOR|XAND|NON\"})");
        }
        JsonNode racine;
        try {
            racine = JSON.readTree(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("Payload de porte invalide (JSON attendu)");
        }
        if (racine == null || !racine.isObject()) {
            throw new IllegalArgumentException("Payload de porte invalide : un objet JSON est attendu");
        }
        racine.fieldNames().forEachRemaining(nom -> {
            if (!"operateur".equals(nom)) {
                throw new IllegalArgumentException("Payload de porte : champ inconnu « " + nom + " »");
            }
        });
        JsonNode v = racine.get("operateur");
        if (v == null || !v.isTextual()) {
            throw new IllegalArgumentException("Payload de porte : operateur obligatoire (ET, OU, XOR, XAND ou NON)");
        }
        try {
            return Operateur.valueOf(v.asText().trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Payload de porte : opérateur inconnu « " + v.asText() + " » (ET, OU, XOR, XAND, NON)");
        }
    }

    /** Raison pour laquelle {@code entrees} liens entrants ne conviennent pas à l'opérateur, ou null. */
    public static String problemeArite(Operateur op, int entrees) {
        if (op == Operateur.NON) {
            return entrees == 1 ? null : "Une porte NON a exactement un lien entrant (" + entrees + " trouvé" + (entrees > 1 ? "s" : "") + ")";
        }
        return entrees >= 2 ? null : "Une porte " + op + " a au moins deux liens entrants (" + entrees + " trouvé" + (entrees > 1 ? "s" : "") + ")";
    }
}
