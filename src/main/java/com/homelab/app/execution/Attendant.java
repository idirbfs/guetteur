package com.homelab.app.execution;

/**
 * Run SUB_CHAIN qui attend la fin d'une production fille : sa production, son identifiant et la tentative en cours quand il
 * s'est inscrit (la conclusion d'une tentative périmée est ignorée).
 */
public record Attendant(long productionId, long runId, int tentative) {

    /** Forme écrite dans le magasin : {@code <production>:<run>:<tentative>}. */
    public String code() {
        return productionId + ":" + runId + ":" + tentative;
    }

    public static Attendant depuis(String code) {
        String[] p = code.split(":");
        return new Attendant(Long.parseLong(p[0]), Long.parseLong(p[1]), Integer.parseInt(p[2]));
    }
}
