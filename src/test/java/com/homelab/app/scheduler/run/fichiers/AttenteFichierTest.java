package com.homelab.app.scheduler.run.fichiers;

import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Decision;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Etat;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Issue;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Mode;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Observation;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Règle d'attente d'un fichier : fonction pure, l'état se reconstruit depuis la valeur persistée. */
class AttenteFichierTest {

    private static final long T0 = 1_000_000L;

    private static Observation presents(String nom, long taille) {
        return Observation.de(Map.of(nom, taille));
    }

    @Test
    void apparitionSansStabiliteConcluDesLaPremiereObservation() {
        Decision d = AttenteFichier.evaluer(Mode.APPEARS, 0, Etat.VIDE, presents("a.csv", 10), T0);
        assertThat(d.issue()).isEqualTo(Issue.CONCLU);
    }

    @Test
    void absentEnModeApparitionResteEnAttenteEtOublieLEtat() {
        Etat ancien = new Etat("x", T0 - 5000);
        Decision d = AttenteFichier.evaluer(Mode.APPEARS, 30, ancien, Observation.AUCUN, T0);
        assertThat(d.issue()).isEqualTo(Issue.ATTENTE);
        assertThat(d.etat()).isEqualTo(Etat.VIDE);
    }

    @Test
    void premiereObservationDemarreLeChronometreDeStabilite() {
        Decision d = AttenteFichier.evaluer(Mode.APPEARS, 30, Etat.VIDE, presents("a.csv", 10), T0);
        assertThat(d.issue()).isEqualTo(Issue.ATTENTE);
        assertThat(d.etat().signature()).isNotBlank();
        assertThat(d.etat().depuisMs()).isEqualTo(T0);
    }

    @Test
    void tailleStableDepuisLeDelaiConclut() {
        Etat etat = AttenteFichier.evaluer(Mode.APPEARS, 30, Etat.VIDE, presents("a.csv", 10), T0).etat();
        Decision tropTot = AttenteFichier.evaluer(Mode.APPEARS, 30, etat, presents("a.csv", 10), T0 + 29_999);
        assertThat(tropTot.issue()).isEqualTo(Issue.ATTENTE);
        assertThat(tropTot.etat()).isEqualTo(etat); // chronomètre inchangé
        Decision assez = AttenteFichier.evaluer(Mode.APPEARS, 30, etat, presents("a.csv", 10), T0 + 30_000);
        assertThat(assez.issue()).isEqualTo(Issue.CONCLU);
    }

    @Test
    void tailleQuiChangeRemetLeChronometreAZero() {
        Etat etat = AttenteFichier.evaluer(Mode.APPEARS, 30, Etat.VIDE, presents("a.csv", 10), T0).etat();
        Decision d = AttenteFichier.evaluer(Mode.APPEARS, 30, etat, presents("a.csv", 20), T0 + 40_000);
        assertThat(d.issue()).isEqualTo(Issue.ATTENTE);
        assertThat(d.etat().depuisMs()).isEqualTo(T0 + 40_000);
    }

    @Test
    void nouveauFichierDansLEnsembleRemetLeChronometreAZero() {
        Etat etat = AttenteFichier.evaluer(Mode.APPEARS, 30, Etat.VIDE, presents("a.csv", 10), T0).etat();
        Map<String, Long> deux = new LinkedHashMap<>();
        deux.put("a.csv", 10L);
        deux.put("b.csv", 5L);
        Decision d = AttenteFichier.evaluer(Mode.APPEARS, 30, etat, Observation.de(deux), T0 + 40_000);
        assertThat(d.issue()).isEqualTo(Issue.ATTENTE);
        assertThat(d.etat().depuisMs()).isEqualTo(T0 + 40_000);
    }

    @Test
    void signatureIndependanteDeLOrdreDesFichiers() {
        Map<String, Long> ab = new LinkedHashMap<>();
        ab.put("a", 1L);
        ab.put("b", 2L);
        Map<String, Long> ba = new LinkedHashMap<>();
        ba.put("b", 2L);
        ba.put("a", 1L);
        assertThat(Observation.de(ab).signature()).isEqualTo(Observation.de(ba).signature());
        assertThat(Observation.de(ab).signature()).isNotEqualTo(Observation.de(Map.of("a", 1L, "b", 3L)).signature());
    }

    @Test
    void disparitionConcluSeulementQuandRienNeCorrespond() {
        assertThat(AttenteFichier.evaluer(Mode.DISAPPEARS, 0, Etat.VIDE, presents("a.csv", 1), T0).issue())
                .isEqualTo(Issue.ATTENTE);
        assertThat(AttenteFichier.evaluer(Mode.DISAPPEARS, 0, Etat.VIDE, Observation.AUCUN, T0).issue())
                .isEqualTo(Issue.CONCLU);
    }

    @Test
    void stabiliteIgnoreeEnModeDisparition() {
        assertThat(AttenteFichier.evaluer(Mode.DISAPPEARS, 600, Etat.VIDE, Observation.AUCUN, T0).issue())
                .isEqualTo(Issue.CONCLU);
    }

    @Test
    void etatSerialiseEtRelu() {
        Etat etat = new Etat("abc123", 42L);
        String ref = AttenteFichier.ecrire(etat);
        assertThat(ref).startsWith("file-watch:");
        assertThat(AttenteFichier.lire(ref)).isEqualTo(etat);
    }

    @Test
    void referenceAbsenteEtrangereOuCorrompueDonneUnEtatVide() {
        assertThat(AttenteFichier.lire(null)).isEqualTo(Etat.VIDE);
        assertThat(AttenteFichier.lire("")).isEqualTo(Etat.VIDE);
        assertThat(AttenteFichier.lire("k8s-job:ns/x")).isEqualTo(Etat.VIDE);
        assertThat(AttenteFichier.lire("file-watch:{pas du json")).isEqualTo(Etat.VIDE);
        assertThat(AttenteFichier.lire("file-watch:{\"sig\":3}")).isEqualTo(Etat.VIDE);
    }

    @Test
    void derniereErreurDeControleSerialiseeEtEffaceeParUneObservationReussie() {
        Etat enErreur = new Etat("abc", 42L).avecErreur("Connection refused");
        assertThat(AttenteFichier.lire(AttenteFichier.ecrire(enErreur))).isEqualTo(enErreur);
        assertThat(AttenteFichier.lire(AttenteFichier.ecrire(Etat.VIDE.avecErreur("x\"y\n")))
                .erreur()).isEqualTo("x\"y\n");
        Decision d = AttenteFichier.evaluer(Mode.APPEARS, 30, enErreur, presents("a.csv", 1), T0);
        assertThat(d.etat().erreur()).isNull();
        Decision stable = AttenteFichier.evaluer(Mode.APPEARS, 30,
                new Etat(presents("a.csv", 1).signature(), T0 - 10_000, "ancienne"), presents("a.csv", 1), T0);
        assertThat(stable.issue()).isEqualTo(Issue.ATTENTE);
        assertThat(stable.etat().erreur()).isNull();
        assertThat(stable.etat().depuisMs()).isEqualTo(T0 - 10_000);
    }

    @Test
    void etatVideNEstPasPersiste() {
        assertThat(AttenteFichier.ecrire(Etat.VIDE)).isNull();
    }
}
