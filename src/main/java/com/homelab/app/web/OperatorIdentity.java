package com.homelab.app.web;

/** Identité de l'auteur d'une action, issue de l'en-tête {@code X-Operator} (« console » par défaut). */
public final class OperatorIdentity {

    private OperatorIdentity() {
    }

    public static String resolve(String header) {
        return header == null || header.isBlank() ? "console" : header;
    }
}
