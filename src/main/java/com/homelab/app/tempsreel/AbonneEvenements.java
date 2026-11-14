package com.homelab.app.tempsreel;

/**
 * Abonné interne aux événements temps réel d'une réplique : reçoit chaque événement émis ici (après complétion, sur
 * le thread de diffusion) et chaque événement lu dans l'outbox et venu d'une autre réplique.
 *
 * <p>Contrat : {@link #surEvenement} est appelé sur le thread de diffusion ou sur celui du lecteur d'outbox. Il ne
 * doit ni bloquer, ni attendre un verrou de base, ni faire d'appel réseau : seulement déposer le travail ailleurs.
 * Une exception est avalée et journalisée par l'appelant.
 */
public interface AbonneEvenements {

    void surEvenement(EvenementTempsReel evenement);
}
