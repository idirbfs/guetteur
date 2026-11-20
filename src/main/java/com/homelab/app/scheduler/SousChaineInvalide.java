package com.homelab.app.scheduler;

/**
 * Définition d'un job SUB_CHAIN refusée (payload invalide, cible inconnue ou non autorisée, cycle, profondeur).
 * Une {@link IllegalArgumentException} : les écrans hérités la renvoient telle quelle en HTTP 400.
 */
public class SousChaineInvalide extends com.homelab.app.web.RequeteInvalide {

    public SousChaineInvalide(String message) {
        super(message);
    }
}
