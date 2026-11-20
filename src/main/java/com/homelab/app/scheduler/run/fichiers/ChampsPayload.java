package com.homelab.app.scheduler.run.fichiers;

import com.homelab.app.web.RequeteInvalide;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.scheduler.run.TemplateRenderer;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Lecture stricte des payloads JSON des jobs SFTP et FILE_WATCH : objet obligatoire, champs inconnus refusés (une
 * faute de frappe comme {@code overwite} ne doit pas être ignorée en silence), types contrôlés. Toutes les erreurs
 * sont des {@link IllegalArgumentException} « Payload TYPE invalide : … ».
 */
public final class ChampsPayload {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TemplateRenderer RENDERER = new TemplateRenderer();

    private final JsonNode objet;
    private final String type;

    private ChampsPayload(JsonNode objet, String type) {
        this.objet = objet;
        this.type = type;
    }

    /**
     * @param type nom du type de job, pour les messages
     * @param autorises noms de champs acceptés
     */
    public static ChampsPayload lire(String payload, String type, Set<String> autorises) {
        JsonNode racine;
        try {
            racine = MAPPER.readTree(payload == null ? "" : payload);
        } catch (Exception e) {
            racine = null;
        }
        if (racine == null || !racine.isObject()) {
            throw new RequeteInvalide("Payload " + type + " invalide : objet JSON attendu");
        }
        for (Iterator<String> noms = racine.fieldNames(); noms.hasNext(); ) {
            String nom = noms.next();
            if (!autorises.contains(nom)) {
                throw new RequeteInvalide("Payload " + type + " invalide : champ inconnu « " + nom + " »");
            }
        }
        return new ChampsPayload(racine, type);
    }

    /** Erreur de payload au format commun, pour les contrôles propres à chaque type. */
    public IllegalArgumentException invalide(String detail) {
        return new RequeteInvalide("Payload " + type + " invalide : " + detail);
    }

    /** Texte du champ, {@code null} s'il est absent ou nul ; refuse un champ qui n'est pas du texte. */
    public String texte(String champ) {
        JsonNode n = objet.get(champ);
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isTextual()) {
            throw invalide("le champ « " + champ + " » doit être du texte");
        }
        return n.asText();
    }

    /** Texte non vide du champ. */
    public String texteObligatoire(String champ) {
        String v = texte(champ);
        if (v == null || v.isBlank()) {
            throw invalide("le champ « " + champ + " » est obligatoire");
        }
        return v;
    }

    public boolean booleen(String champ, boolean defaut) {
        JsonNode n = objet.get(champ);
        if (n == null || n.isNull()) {
            return defaut;
        }
        if (!n.isBoolean()) {
            throw invalide("le champ « " + champ + " » doit être un booléen");
        }
        return n.asBoolean();
    }

    /** Entier strictement positif, {@code null} s'il est absent. */
    public Long entierPositif(String champ) {
        JsonNode n = objet.get(champ);
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isIntegralNumber() || n.asLong() < 1) {
            throw invalide("le champ « " + champ + " » doit être un entier strictement positif");
        }
        return n.asLong();
    }

    /** Entier positif ou nul, {@code null} s'il est absent. */
    public Long entierPositifOuNul(String champ) {
        JsonNode n = objet.get(champ);
        if (n == null || n.isNull()) {
            return null;
        }
        if (!n.isIntegralNumber() || n.asLong() < 0) {
            throw invalide("le champ « " + champ + " » doit être un entier positif ou nul");
        }
        return n.asLong();
    }

    /**
     * Rend {@code {{NOM}}} dans une valeur de chemin ou de motif. Un sentinelle en tête évite que le moteur de rendu
     * prenne une valeur commençant par {@code [} ou {@code {} pour du JSON : le rendu est toujours brut.
     *
     * @throws com.homelab.app.scheduler.run.UnknownVariableException variable inconnue
     */
    public static String rendre(String valeur, Map<String, String> variables) {
        if (valeur == null) {
            return null;
        }
        return RENDERER.render('\u0001' + valeur, variables).substring(1);
    }

    /** Refuse le texte qui contient un caractère de contrôle (NUL, retour à la ligne…). */
    public static boolean contientCaractereDeControle(String texte) {
        return texte.chars().anyMatch(c -> c < 0x20 || c == 0x7f);
    }
}
