package com.homelab.app.runs;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Centiles approchés depuis un histogramme (interpolation linéaire dans la tranche). */
class CentilesTest {

    private static final long[] BORNES = Tranches.BORNES_DUREE_MS;

    private static long[] histo(int index, long nombre) {
        long[] h = new long[Tranches.NB];
        h[index] = nombre;
        return h;
    }

    @Test
    void centileDansLaTrancheInterpole() {
        // 10 valeurs toutes dans la 2e tranche (100, 500] : p50 = milieu = 300
        assertThat(Centiles.centile(histo(1, 10), BORNES, 0.5)).isEqualTo(300.0);
        // 1re tranche : la borne précédente est 0
        assertThat(Centiles.centile(histo(0, 10), BORNES, 0.5)).isEqualTo(50.0);
    }

    @Test
    void centileTrouveLaBonneTrancheSurPlusieurs() {
        long[] h = new long[Tranches.NB];
        h[0] = 50;  // ≤ 100
        h[2] = 50;  // (500, 1000]
        // rang p50 = 50 : fin de la 1re tranche = 100 ; p75 : milieu de la 3e = 750
        assertThat(Centiles.centile(h, BORNES, 0.5)).isEqualTo(100.0);
        assertThat(Centiles.centile(h, BORNES, 0.75)).isEqualTo(750.0);
    }

    @Test
    void derniereTrancheOuverteRenvoieLaBornePrecedente() {
        assertThat(Centiles.centile(histo(Tranches.NB - 1, 4), BORNES, 0.95)).isEqualTo(3_600_000.0);
    }

    @Test
    void totalNulDonneNull() {
        assertThat(Centiles.centile(new long[Tranches.NB], BORNES, 0.5)).isNull();
    }
}
