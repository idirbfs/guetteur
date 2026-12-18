package com.homelab.guetteur.versionnee;

/** L'avis d'une application : « je vais déposer, activable à cette date ». Dates en secondes epoch UTC. */
public record Annonce(long id, String application, long activation, long expireLe, StatutAnnonce statut, Long lot) {
}
