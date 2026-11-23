package com.homelab.app.execution;

/**
 * Besoin d'un job en ressource, tel que le moteur le passe au magasin : identifiants et quantités seulement (la capacité et
 * le TTL viennent de la configuration, jamais d'une valeur stockée ; {@code nom} sert au motif d'attente, il n'est pas écrit).
 */
public record BesoinRessource(long ressourceId, String nom, int quantite, int capacite, long ttlSecondes) {
}
