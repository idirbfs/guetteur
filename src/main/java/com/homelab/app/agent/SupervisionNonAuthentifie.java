package com.homelab.app.agent;

/** L'agent du jeton n'existe plus (supprimé entre le filtre et l'appel) : traité comme un jeton inconnu, 401 sans corps. */
public class SupervisionNonAuthentifie extends RuntimeException {
    public SupervisionNonAuthentifie() {
        super("agent inconnu", null, false, false);
    }
}
