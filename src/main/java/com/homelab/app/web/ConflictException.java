package com.homelab.app.web;

/** L'action demandée est incompatible avec l'état courant de la ressource (HTTP 409). */
public class ConflictException extends RuntimeException {
    /** Code d'erreur stable lu par le front ({@code ETAT_CHANGE}, {@code PRIS_PAR_AUTRE}) ; nul = pas de code. */
    private final String code;

    public ConflictException(String message) {
        this(message, null);
    }

    public ConflictException(String message, String code) {
        super(message);
        this.code = code;
    }

    /** L'état n'est plus celui que l'opérateur a vu, ou ne permet pas le geste. */
    public static ConflictException etatChange(String message) {
        return new ConflictException(message, "ETAT_CHANGE");
    }

    public String getCode() {
        return code;
    }
}
