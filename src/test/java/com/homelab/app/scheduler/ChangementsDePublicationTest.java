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
}
