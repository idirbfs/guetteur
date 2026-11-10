package com.homelab.app.scheduler.run.ssh;

import org.apache.sshd.client.session.ClientSession;

/**
 * Annulation et délai d'une exécution SSH/SFTP : deux drapeaux et la session ouverte. L'abort d'un opérateur comme
 * l'échéance du délai ferment la session, ce qui débloque toute lecture ou écriture en cours.
 */
public final class EtatAnnulable {

    private volatile boolean annule;
    private volatile boolean delaiDepasse;
    private volatile ClientSession session;

    /** Mémorise la session ; si l'abort ou le délai est déjà arrivé, la ferme aussitôt. */
    public void enregistrer(ClientSession s) {
        session = s;
        if (annule || delaiDepasse) {
            s.close(true);
        }
    }

    public void annuler() {
        annule = true;
        fermer();
    }

    public void expirer() {
        delaiDepasse = true;
        fermer();
    }

    public boolean annule() {
        return annule;
    }

    public boolean delaiDepasse() {
        return delaiDepasse;
    }

    private void fermer() {
        ClientSession s = session;
        if (s != null) {
            s.close(true);
        }
    }

    /** @throws IllegalStateException si le run est annulé ou si le délai est dépassé */
    public void controler() {
        if (annule) {
            throw new IllegalStateException("Run annulé");
        }
        if (delaiDepasse) {
            throw new IllegalStateException("Délai dépassé");
        }
    }
}
