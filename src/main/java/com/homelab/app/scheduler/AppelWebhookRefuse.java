package com.homelab.app.scheduler;

/** Appel de webhook refusé : code HTTP et message (jamais le jeton). */
public class AppelWebhookRefuse extends RuntimeException {

    private final int statut;

    public AppelWebhookRefuse(int statut, String message) {
        super(message);
        this.statut = statut;
    }

    public int statut() {
        return statut;
    }
}
