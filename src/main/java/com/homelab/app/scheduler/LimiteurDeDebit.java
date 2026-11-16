package com.homelab.app.scheduler;

import java.util.concurrent.ConcurrentHashMap;

/** Limiteur à fenêtre fixe d'une minute, en mémoire (par réplique), par clé. */
public class LimiteurDeDebit {

    private static final long FENETRE_MS = 60_000;
    private static final int PURGE_A = 10_000;

    private record Fenetre(long debut, int compte) {
    }

    private final ConcurrentHashMap<String, Fenetre> fenetres = new ConcurrentHashMap<>();

    /** Compte un événement ; faux si la limite de la minute en cours est dépassée. */
    public boolean accepter(String cle, int limite, long maintenantMs) {
        if (fenetres.size() > PURGE_A) {
            fenetres.entrySet().removeIf(e -> maintenantMs - e.getValue().debut() >= FENETRE_MS);
        }
        Fenetre f = fenetres.merge(cle, new Fenetre(maintenantMs, 1),
                (ancienne, neuve) -> maintenantMs - ancienne.debut() >= FENETRE_MS
                        ? neuve : new Fenetre(ancienne.debut(), ancienne.compte() + 1));
        return f.compte() <= limite;
    }

    /** Vrai si la clé a déjà atteint la limite dans la minute en cours (sans compter un événement de plus). */
    public boolean atteinte(String cle, int limite, long maintenantMs) {
        Fenetre f = fenetres.get(cle);
        return f != null && maintenantMs - f.debut() < FENETRE_MS && f.compte() >= limite;
    }
}
