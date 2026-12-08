package com.homelab.guetteur.livestatus;

/** Ce qu'un client Livestatus peut envoyer : une lecture ou une commande. */
public sealed interface Demande permits Requete, Commande {
}
