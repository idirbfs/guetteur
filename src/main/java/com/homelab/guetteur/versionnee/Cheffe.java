package com.homelab.guetteur.versionnee;

import com.homelab.guetteur.secours.Verrou;
import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Qui scrute le NAS et active les lots : une seule instance à la fois, désignée par un verrou Redis qu'elle renouvelle à
 * chaque appel. Sans Redis, l'instance est cheffe (une seule instance). Redis en panne : personne n'est cheffe, la
 * configuration en place reste.
 */
public class Cheffe implements BooleanSupplier, AutoCloseable {

    private final String url;
    private final String cle;
    private final Duration duree;
    private Verrou verrou;
    private volatile boolean detenu;

    /** @param url Redis ; vide : toujours cheffe */
    public Cheffe(String url, String cle, Duration duree) {
        this.url = url;
        this.cle = cle;
        this.duree = duree;
    }

    @Override
    public synchronized boolean getAsBoolean() {
        if (url.isBlank()) {
            detenu = true;
            return true;
        }
        try {
            if (verrou == null) {
                verrou = new Verrou(url, cle, duree);
            }
            detenu = verrou.renouveler();
            return detenu;
        } catch (RuntimeException e) {
            // connexion absente ou rompue : on repart d'une connexion neuve au prochain appel
            detenu = false;
            fermer();
            throw e;
        }
    }

    /** Cette instance était cheffe au dernier appel (sans appeler Redis). */
    public boolean detenu() {
        return detenu;
    }

    private void fermer() {
        if (verrou != null) {
            try {
                verrou.close();
            } catch (RuntimeException e) {
                // le verrou expirera seul
            }
            verrou = null;
        }
    }

    @Override
    public synchronized void close() {
        fermer();
    }
}
