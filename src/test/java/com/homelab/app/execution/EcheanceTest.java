package com.homelab.app.execution;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EcheanceTest {

    @Test
    void echeanceFormatAllerRetour() {
        String m = Echeance.timeout(12, 34, 2);
        assertThat(m).isEqualTo("timeout:12:34:2");
        assertThat(Echeance.lire(m)).isEqualTo(new Echeance("timeout", 12, 34, 2));
        assertThat(Echeance.lire(m).membre()).isEqualTo(m);
    }

    @Test
    void membreInconnuOuIllisibleRenduNul() {
        assertThat(Echeance.lire("timeout:1:2")).isNull();
        assertThat(Echeance.lire("timeout:a:2:3")).isNull();
        assertThat(Echeance.lire(null)).isNull();
    }
}
