package com.homelab.app.execution;

/**
 * Issue d'une réservation de jetons. {@code REFUSEE} : {@code ressourceId}, {@code utilise} et {@code capacite} décrivent la
 * première ressource (par id croissant) qui manque. {@code NON_ELIGIBLE} : le run n'est ni {@code WAITING} ni en attente de ressource.
 */
public record ResultatReservation(Etat etat, long ressourceId, int utilise, int capacite) {

    public enum Etat { RESERVEE, REFUSEE, NON_ELIGIBLE }

    public static final ResultatReservation RESERVEE = new ResultatReservation(Etat.RESERVEE, 0, 0, 0);
    public static final ResultatReservation NON_ELIGIBLE = new ResultatReservation(Etat.NON_ELIGIBLE, 0, 0, 0);

    public boolean reservee() {
        return etat == Etat.RESERVEE;
    }
}
