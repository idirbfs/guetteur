package com.homelab.app.scheduler;

/**
 * Le lease moteur a changé de porteur (autre réplique, epoch différent) depuis le début du tick en cours : toute écriture
 * du moteur est refusée (fencing) et le tick s'arrête. Levée dans une transaction, elle l'annule.
 */
public class LeasePerdu extends IllegalStateException {

    public LeasePerdu(String message) {
        super(message);
    }
}
