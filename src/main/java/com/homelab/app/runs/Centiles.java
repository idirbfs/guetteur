package com.homelab.app.runs;

/** Centiles approchés depuis un histogramme de {@link Tranches} (interpolation linéaire dans la tranche). */
public final class Centiles {

    private Centiles() {
    }

    /**
     * @param histo    nombre de valeurs par tranche
     * @param bornesMs bornes hautes des tranches (la dernière, ouverte, n'est jamais utilisée comme valeur)
     * @param q        quantile entre 0 et 1
     * @return la valeur approchée en ms, ou {@code null} si l'histogramme est vide ; pour la tranche ouverte, la borne
     * haute de la tranche précédente
     */
    public static Double centile(long[] histo, long[] bornesMs, double q) {
        long total = 0;
        for (long n : histo) {
            total += n;
        }
        if (total == 0) {
            return null;
        }
        double rang = q * total;
        long cumule = 0;
        for (int i = 0; i < histo.length; i++) {
            if (histo[i] == 0) {
                continue;
            }
            double avant = i == 0 ? 0 : bornesMs[i - 1];
            if (i == histo.length - 1) {
                return avant; // tranche ouverte : on ne peut que plafonner à la borne précédente
            }
            if (cumule + histo[i] >= rang) {
                double part = (rang - cumule) / histo[i];
                return avant + part * (bornesMs[i] - avant);
            }
            cumule += histo[i];
        }
        return (double) bornesMs[histo.length - 2];
    }
}
