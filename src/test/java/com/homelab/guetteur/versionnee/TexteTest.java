package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TexteTest {

    @Test
    void normaliserUnifieLesFinsDeLigneRetireLesEspacesDeFinEtLesLignesVides() {
        assertEquals("a\nb\n", Texte.normaliser("a \r\n\r\n\r\nb\t\r\n"));
    }

    @Test
    void normaliserGardeL_indentationEnTete() {
        assertEquals("define host {\n    name x\n}\n", Texte.normaliser("define host {  \n    name x\n\n}\n"));
    }

    @Test
    void deuxTextesQuiNeDifferentQueParLesBlancsOntLaMemeEmpreinte() {
        String a = Texte.normaliser("define host {\n  name x\n}\n");
        String b = Texte.normaliser("define host {  \r\n\r\n  name x \r\n}");
        assertEquals(Texte.empreinte(a), Texte.empreinte(b));
    }

    @Test
    void uneDirectiveDifferenteChangeL_empreinte() {
        assertNotEquals(Texte.empreinte(Texte.normaliser("name x\n")), Texte.empreinte(Texte.normaliser("name y\n")));
    }

    @Test
    void l_empreinteFait64HexadecimauxMinuscules() {
        assertTrue(Texte.empreinte("abc\n").matches("[0-9a-f]{64}"));
    }
}
