package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Job de type ERREUR_APPLICATION : met la production en erreur avec un message. Payload {@code {"message":"texte"}}
 * (les variables {@code {{NOM}}} sont rendues par le moteur). Pur : ni DOM ni base.
 */
public final class ErreurApplication {

    /** Longueur maximale du message (colonne {@code production.message_erreur}). */
    public static final int MESSAGE_MAX = 500;

    private static final ObjectMapper JSON = new ObjectMapper();

    private ErreurApplication() {
    }

    /** Message du payload (non rendu) ; {@link IllegalArgumentException} (message en français) si le payload est invalide. */
    public static String lireMessage(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Le payload d'un job « erreur d'application » est obligatoire ({\"message\":\"texte\"})");
        }
        JsonNode racine;
        try {
            racine = JSON.readTree(payload);
        } catch (Exception e) {
            throw new IllegalArgumentException("Payload d'erreur d'application invalide (JSON attendu)");
        }
        if (racine == null || !racine.isObject()) {
            throw new IllegalArgumentException("Payload d'erreur d'application invalide : un objet JSON est attendu");
        }
        racine.fieldNames().forEachRemaining(nom -> {
            if (!"message".equals(nom)) {
                throw new IllegalArgumentException("Payload d'erreur d'application : champ inconnu « " + nom + " »");
            }
        });
        JsonNode v = racine.get("message");
        if (v == null || !v.isTextual() || v.asText().isBlank()) {
            throw new IllegalArgumentException("Payload d'erreur d'application : message obligatoire");
        }
        if (v.asText().length() > MESSAGE_MAX) {
            throw new IllegalArgumentException("Payload d'erreur d'application : message limité à " + MESSAGE_MAX + " caractères");
        }
        return v.asText();
    }

    /** Raccourcit le message rendu à la limite de la colonne. */
    public static String borner(String message) {
        return message.length() <= MESSAGE_MAX ? message : message.substring(0, MESSAGE_MAX);
    }
}
