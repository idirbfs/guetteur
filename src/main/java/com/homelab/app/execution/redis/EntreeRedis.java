package com.homelab.app.execution.redis;

/** Entrée {@code hote:port[/base]} de {@code scheduler.moteur.redis-hotes}. */
public record EntreeRedis(String hote, int port, int base) {

    /** Lit une entrée ; {@code baseParDefaut} si elle n'a pas de {@code /base}. */
    public static EntreeRedis lire(String brut, int baseParDefaut) {
        String e = brut.trim();
        int base = baseParDefaut;
        int barre = e.indexOf('/');
        if (barre >= 0) {
            base = entier(e.substring(barre + 1), brut);
            e = e.substring(0, barre);
        }
        int deuxPoints = e.lastIndexOf(':');
        if (deuxPoints <= 0) {
            throw new IllegalStateException("scheduler.moteur.redis-hotes : entrée « " + brut.trim() + " » invalide (hote:port[/base] attendu).");
        }
        return new EntreeRedis(e.substring(0, deuxPoints), entier(e.substring(deuxPoints + 1), brut), base);
    }

    private static int entier(String v, String entree) {
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("scheduler.moteur.redis-hotes : entrée « " + entree.trim() + " » invalide (hote:port[/base] attendu).");
        }
    }

    /** Nom d'affichage {@code hote:port/base}. */
    public String nom() {
        return hote + ":" + port + "/" + base;
    }
}
