package com.homelab.app.web;

/**
 * Requête refusée parce que son contenu est invalide (champ manquant, valeur hors bornes, référence inconnue…) : 400
 * avec le message, qui s'adresse à l'utilisateur.
 * <p>
 * Hérite d'{@link IllegalArgumentException} pour que le code qui intercepte déjà ce type continue de fonctionner. À
 * l'inverse, une {@code IllegalArgumentException} qui n'est PAS une {@code RequeteInvalide} est une erreur interne
 * (JDK, bibliothèque, invariant violé) : 500 journalisée, voir {@link RestExceptionHandler}.
 */
public class RequeteInvalide extends IllegalArgumentException {

    public RequeteInvalide(String message) {
        super(message);
    }

    public RequeteInvalide(String message, Throwable cause) {
        super(message, cause);
    }
}
