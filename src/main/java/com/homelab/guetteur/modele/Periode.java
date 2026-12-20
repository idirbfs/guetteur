package com.homelab.guetteur.modele;

/** Intervalle de temps, bornes comprises, hors duquel une requête ne peut rien retenir. */
public record Periode(long depuis, long jusqua) {

    public static final Periode TOUT = new Periode(0, Long.MAX_VALUE);

    public Periode et(Periode autre) {
        return new Periode(Math.max(depuis, autre.depuis), Math.min(jusqua, autre.jusqua));
    }

    public Periode ou(Periode autre) {
        return new Periode(Math.min(depuis, autre.depuis), Math.max(jusqua, autre.jusqua));
    }
}
