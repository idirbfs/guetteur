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

    /** Code d'erreur stable lu par le front ; {@code INVALIDE} par défaut. */
    private final String code;

    public RequeteInvalide(String message) {
        this(message, (String) null);
    }

    public RequeteInvalide(String message, String code) {
        super(message);
        this.code = code == null ? "INVALIDE" : code;
    }

    public RequeteInvalide(String message, Throwable cause) {
        super(message, cause);
        this.code = "INVALIDE";
    }

    /** Motif obligatoire absent pour un geste d'exploitation. */
    public static RequeteInvalide motifObligatoire(String geste) {
        return new RequeteInvalide("Motif obligatoire pour " + geste, "MOTIF_OBLIGATOIRE");
    }

    public String getCode() {
        return code;
    }
}
