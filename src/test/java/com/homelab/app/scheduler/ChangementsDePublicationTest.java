package com.homelab.app.scheduler;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Borne de la liste des changements d'une publication (colonne {@code audit_log.details}). */
class ChangementsDePublicationTest {

    @Test
    void auPlus200LibellesDontUnResumeDuReste() {
        ChangementsDePublication changements = new ChangementsDePublication();
        for (int i = 1; i <= 250; i++) {
            changements.etapeAjoutee("E" + i);
        }

        List<String> libelles = changements.libelles();

        assertThat(libelles).hasSize(200);
        assertThat(libelles.get(0)).isEqualTo("étape ajoutée : E1");
        assertThat(libelles.get(198)).isEqualTo("étape ajoutée : E199");
        assertThat(libelles.get(199)).isEqualTo("… 51 autres changements");
    }

    @Test
    void exactement200LibellesNeSontPasResumes() {
        ChangementsDePublication changements = new ChangementsDePublication();
        for (int i = 1; i <= 200; i++) {
            changements.etapeAjoutee("E" + i);
        }

        assertThat(changements.libelles()).hasSize(200).last().isEqualTo("étape ajoutée : E200");
    }

    @Test
    void deplacementsSeparesDesChangementsDeContenu() {
        ChangementsDePublication changements = new ChangementsDePublication();
        assertThat(changements.aDesChangements()).isFalse();
        assertThat(changements.aDesDeplacements()).isFalse();

        changements.etapeDeplacee("A", 12.0, 40.0, 120.5, 80.0);
        changements.etapeDeplacee("B", null, null, 5.0, 6.0);

        assertThat(changements.aDesChangements()).as("un déplacement n'est pas un changement de contenu").isFalse();
        assertThat(changements.aDesDeplacements()).isTrue();
        assertThat(changements.libelles()).isEmpty();
        assertThat(changements.libellesDeDeplacement()).containsExactly(
                "étape déplacée : A (12 ; 40 → 120.5 ; 80)",
                "étape placée : B (5 ; 6)");

        changements.etapeAjoutee("C");
        assertThat(changements.aDesChangements()).isTrue();
        assertThat(changements.libellesDePublication()).containsExactly(
                "étape ajoutée : C",
                "étape déplacée : A (12 ; 40 → 120.5 ; 80)",
                "étape placée : B (5 ; 6)");
    }

    @Test
    void nombresSansZerosInutilesNiNotationScientifique() {
        ChangementsDePublication changements = new ChangementsDePublication();

        changements.etapeDeplacee("A", 0.0, -0.0, 100000.0, 0.0000001);

        assertThat(changements.libellesDeDeplacement())
                .containsExactly("étape déplacée : A (0 ; 0 → 100000 ; 0.0000001)");
    }

    @Test
    void libellesDePublicationBornesA200AvecResume() {
        ChangementsDePublication changements = new ChangementsDePublication();
        for (int i = 1; i <= 150; i++) {
            changements.etapeAjoutee("E" + i);
        }
        for (int i = 1; i <= 100; i++) {
            changements.etapeDeplacee("E" + i, 0.0, 0.0, 1.0, 1.0);
        }

        List<String> libelles = changements.libellesDePublication();

        assertThat(libelles).hasSize(200);
        assertThat(libelles.get(149)).isEqualTo("étape ajoutée : E150");
        assertThat(libelles.get(150)).isEqualTo("étape déplacée : E1 (0 ; 0 → 1 ; 1)");
        assertThat(libelles.get(199)).isEqualTo("… 51 autres changements");
    }
}
