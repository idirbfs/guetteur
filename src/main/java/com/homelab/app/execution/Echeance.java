package com.homelab.app.execution;

/**
 * Échéance de suivi d'un run, telle qu'elle est inscrite dans le magasin : {@code <type>:<production>:<run>:<tentative>}
 * (identifiants seulement, jamais de secret). Le type {@link #TIMEOUT} rattrape un run resté {@code RUNNING} sans fin.
 */
public record Echeance(String type, long production, long run, int tentative) {

    /** Run démarré dont aucune fin n'est arrivée avant le seuil de réconciliation. */
    public static final String TIMEOUT = "timeout";

    public static String timeout(long production, long run, int tentative) {
        return TIMEOUT + ":" + production + ":" + run + ":" + tentative;
    }

    /** Lit un membre ; {@code null} si le format est inconnu (membre d'une autre version, ignoré). */
    public static Echeance lire(String membre) {
        if (membre == null) {
            return null;
        }
        String[] p = membre.split(":");
        if (p.length != 4) {
            return null;
        }
        try {
            return new Echeance(p[0], Long.parseLong(p[1]), Long.parseLong(p[2]), Integer.parseInt(p[3]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public String membre() {
        return type + ":" + production + ":" + run + ":" + tentative;
    }
}
