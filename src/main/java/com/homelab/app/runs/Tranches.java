package com.homelab.app.runs;

/**
 * Tranches des histogrammes de cumul (colonnes {@code d01..d12} durée, {@code r01..r12} retard) : l'index d'une valeur est
 * celui de la première borne supérieure ou égale ; la dernière tranche (index 11) n'a pas de borne.
 */
public final class Tranches {

    /** Bornes hautes de durée en ms (la 12e tranche est ouverte). */
    public static final long[] BORNES_DUREE_MS = {100, 500, 1_000, 2_000, 5_000, 10_000, 30_000, 60_000, 300_000, 900_000,
            3_600_000, Long.MAX_VALUE};

    /** Bornes hautes de retard en ms (la 12e tranche est ouverte). */
    public static final long[] BORNES_RETARD_MS = {50, 100, 250, 500, 1_000, 2_000, 5_000, 10_000, 30_000, 60_000, 300_000,
            Long.MAX_VALUE};

    public static final int NB = 12;

    private Tranches() {
    }

    public static int indexDuree(long ms) {
        return index(BORNES_DUREE_MS, ms);
    }

    public static int indexRetard(long ms) {
        return index(BORNES_RETARD_MS, ms);
    }

    private static int index(long[] bornes, long ms) {
        for (int i = 0; i < bornes.length - 1; i++) {
            if (ms <= bornes[i]) {
                return i;
            }
        }
        return bornes.length - 1;
    }

    /** Nom de colonne : {@code colonne('d', 0)} = {@code d01}. */
    public static String colonne(char prefixe, int index) {
        return prefixe + (index < 9 ? "0" : "") + (index + 1);
    }
}
