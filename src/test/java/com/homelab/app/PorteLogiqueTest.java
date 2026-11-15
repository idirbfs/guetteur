package com.homelab.app;

import com.homelab.app.scheduler.PorteLogique;
import com.homelab.app.scheduler.PorteLogique.Operateur;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tables de vérité et validation des portes logiques (ET, OU, XOR, XAND, NON). */
class PorteLogiqueTest {

    private static boolean ev(Operateur op, Boolean... entrees) {
        return PorteLogique.evaluer(op, List.of(entrees));
    }

    @Test
    void et() {
        assertThat(ev(Operateur.ET, true, true, true)).isTrue();
        assertThat(ev(Operateur.ET, true, false, true)).isFalse();
    }

    @Test
    void ou() {
        assertThat(ev(Operateur.OU, false, false, true)).isTrue();
        assertThat(ev(Operateur.OU, false, false)).isFalse();
    }

    @Test
    void xorExactementUneEntreeVraie() {
        assertThat(ev(Operateur.XOR, true, false, false)).isTrue();
        assertThat(ev(Operateur.XOR, true, true, false)).isFalse();
        assertThat(ev(Operateur.XOR, false, false, false)).isFalse();
    }

    @Test
    void xandToutesVraiesOuToutesFausses() {
        assertThat(ev(Operateur.XAND, true, true, true)).isTrue();
        assertThat(ev(Operateur.XAND, false, false)).isTrue();
        assertThat(ev(Operateur.XAND, true, false, true)).isFalse();
    }

    @Test
    void nonInverseSonUniqueEntree() {
        assertThat(ev(Operateur.NON, true)).isFalse();
        assertThat(ev(Operateur.NON, false)).isTrue();
    }

    @Test
    void lectureDuPayload() {
        assertThat(PorteLogique.lire("{\"operateur\":\"OU\"}")).isEqualTo(Operateur.OU);
        assertThat(PorteLogique.lire(" {\"operateur\": \"xor\"} ")).isEqualTo(Operateur.XOR);
        assertThatThrownBy(() -> PorteLogique.lire(null)).hasMessageContaining("obligatoire");
        assertThatThrownBy(() -> PorteLogique.lire("pas du json")).hasMessageContaining("JSON");
        assertThatThrownBy(() -> PorteLogique.lire("{\"operateur\":\"NAND\"}")).hasMessageContaining("inconnu");
        assertThatThrownBy(() -> PorteLogique.lire("{\"operateur\":\"ET\",\"x\":1}")).hasMessageContaining("champ");
    }

    @Test
    void arite() {
        assertThat(PorteLogique.problemeArite(Operateur.NON, 1)).isNull();
        assertThat(PorteLogique.problemeArite(Operateur.NON, 2)).contains("exactement un");
        assertThat(PorteLogique.problemeArite(Operateur.ET, 1)).contains("au moins deux");
        assertThat(PorteLogique.problemeArite(Operateur.XOR, 3)).isNull();
    }
}
