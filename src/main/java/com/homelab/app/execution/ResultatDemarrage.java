package com.homelab.app.execution;

/**
 * Issue d'un démarrage : {@code DEMARRE} (acquitté, on peut lancer), {@code NON_ACQUITTE} (WAIT non acquitté : le run est
 * revenu PENDING dans sa file, rien ne doit être lancé), {@code PERDU} (jeton ou statut différent). {@code retardMs} :
 * attente entre la mise en file et le démarrage (0 sauf {@code DEMARRE}).
 */
public record ResultatDemarrage(Issue issue, long retardMs) {

    /** Issues possibles. */
    public enum Issue { DEMARRE, NON_ACQUITTE, PERDU }
}
