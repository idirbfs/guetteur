package com.homelab.app.scheduler.run.sorties;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SortiesUnitTest {

    @Test
    void stdoutLitLesLignesSortieEtIgnoreLeReste() {
        var m = SortiesShell.depuisStdout("bruit\n##sortie A=1\n  ##sortie B=2\n##sortie C=x=y\n##sortie bad=1\n##sortie PATH=z\n", false);
        assertThat(m).containsOnlyKeys("A", "C").containsEntry("A", "1").containsEntry("C", "x=y");
    }

    @Test
    void fluxTronqueIgnoreLaDerniereLigneIncomplete() {
        assertThat(SortiesShell.depuisStdout("##sortie A=1\n##sortie B=par", true)).containsOnlyKeys("A");
        assertThat(SortiesShell.depuisStdout("##sortie A=1\n##sortie B=par", false)).containsOnlyKeys("A", "B");
    }

    @Test
    void valeurBorneeEtNombreBorne() {
        assertThat(SortiesShell.depuisStdout("##sortie A=" + "x".repeat(5000), false).get("A")).hasSize(SortiesShell.MAX_VALEUR);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            sb.append("##sortie V").append(i).append("=1\n");
        }
        assertThat(SortiesShell.depuisStdout(sb.toString(), false)).hasSize(SortiesShell.MAX_SORTIES);
    }

    @Test
    void fichierEtFusion() {
        var f = SortiesShell.depuisFichier("A=fichier\r\nB=2\n");
        assertThat(SortiesShell.fusion(SortiesShell.depuisStdout("##sortie A=stdout\n##sortie C=3", false), f))
                .containsEntry("A", "fichier").containsEntry("B", "2").containsEntry("C", "3");
    }

    @Test
    void extractionJson() {
        var j = ExtractionJson.lire("{\"a\":{\"b\":[{\"c\":\"x\"},{\"c\":7}]},\"n\":null,\"t\":true}");
        assertThat(ExtractionJson.extraire(j, "a.b[0].c")).contains("x");
        assertThat(ExtractionJson.extraire(j, "$.a.b[1].c")).contains("7");
        assertThat(ExtractionJson.extraire(j, "t")).contains("true");
        assertThat(ExtractionJson.extraire(j, "a.b[5].c")).isEmpty();
        assertThat(ExtractionJson.extraire(j, "n")).isEmpty();
        assertThat(ExtractionJson.extraire(j, "absent.x")).isEmpty();
        assertThat(ExtractionJson.extraire(j, "a.b[0]")).contains("{\"c\":\"x\"}");
        assertThat(ExtractionJson.lire("pas json")).isNull();
    }

    @Test
    void declaration() {
        assertThat(DeclarationDeSorties.analyser("A=a.b\n# commentaire\n\nB=c").variables()).containsKeys("A", "B");
        assertThat(DeclarationDeSorties.premierProbleme("a=minuscule")).contains("Nom de variable invalide");
        assertThat(DeclarationDeSorties.premierProbleme("PATH=x")).contains("réservé");
        assertThat(DeclarationDeSorties.premierProbleme("APP0000_SORTIES=x")).contains("réservé");
        assertThat(DeclarationDeSorties.premierProbleme("A")).contains("attendu NOM=source");
        assertThat(DeclarationDeSorties.premierProbleme("A=1\nA=2")).contains("deux fois");
        assertThat(DeclarationDeSorties.premierProbleme(null)).isNull();
    }
}
