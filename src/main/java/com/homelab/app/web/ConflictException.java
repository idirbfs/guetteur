package com.homelab.app.web;

/** L'action demandée est incompatible avec l'état courant de la ressource (HTTP 409). */
public class ConflictException extends RuntimeException {
    public ConflictException(String message) {
        super(message);
    }
}
