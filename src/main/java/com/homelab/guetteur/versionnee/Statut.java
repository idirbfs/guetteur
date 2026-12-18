package com.homelab.guetteur.versionnee;

/** Où en est un lot : programmé, actif, remplacé par un plus récent, refusé à la création, échoué à l'activation, annulé. */
public enum Statut {
    PROGRAMME, ACTIF, REMPLACE, REFUSE, ECHEC, ANNULE
}
