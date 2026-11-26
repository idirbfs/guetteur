package com.homelab.app.scheduler.limites;

import com.homelab.app.scheduler.SchedulerProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Calcul de l'état de la contre-pression (hystérésis), sans Redis ni Spring. */
class EtatContrePressionTest {

    private static final Instant T = Instant.parse("2026-11-26T10:00:00Z");

    private SchedulerProperties.Moteur.ContrePression cfg;
    private EtatContrePression etat;

    @BeforeEach
    void init() {
        cfg = new SchedulerProperties().getMoteur().getContrePression();
        cfg.setEnabled(true);
        cfg.setRetardEntreeMs(60_000);
        cfg.setRetardSortieMs(15_000);
        cfg.setDureeMinimaleMs(60_000);
        cfg.setSortiePourcent(80);
        etat = new EtatContrePression();
    }

    private static EtatContrePression.Mesure retard(long ms) {
        return new EtatContrePression.Mesure(ms, -1, -1);
    }

    private boolean evaluer(EtatContrePression.Mesure m, long secondes) {
        return etat.evaluer(m, T.plusSeconds(secondes), cfg);
    }

    @Test
    void inactiveParDefautEtSousLeSeuil() {
        assertThat(etat.active()).isFalse();
        assertThat(evaluer(retard(59_999), 0)).isFalse();
        assertThat(etat.motif()).isNull();
    }

    @Test
    void activeQuandLeRetardAtteintLeSeuilDEntree() {
        assertThat(evaluer(retard(60_000), 0)).isTrue();
        assertThat(etat.active()).isTrue();
        assertThat(etat.motif()).isEqualTo(EtatContrePression.Motif.RETARD);
        assertThat(etat.depuis()).isEqualTo(T);
    }

    @Test
    void resteActiveEntreLesDeuxSeuils() {
        evaluer(retard(70_000), 0);
        assertThat(evaluer(retard(30_000), 120)).isTrue(); // sous l'entrée mais au-dessus de la sortie : hystérésis
        assertThat(evaluer(retard(15_000), 180)).isTrue(); // la sortie est stricte
        assertThat(evaluer(retard(14_999), 240)).isFalse();
        assertThat(etat.motif()).isNull();
        assertThat(etat.depuis()).isNull();
    }

    @Test
    void dureeMinimaleAvantLaSortie() {
        evaluer(retard(70_000), 0);
        assertThat(evaluer(retard(0), 30)).isTrue(); // retour à la normale trop tôt : on reste actif
        assertThat(evaluer(retard(0), 59)).isTrue();
        assertThat(evaluer(retard(0), 60)).isFalse();
    }

    @Test
    void plafondDeRunsActifsAvecSortieAQuatreVingtPourcent() {
        cfg.setPlafondRunsActifs(1000);
        assertThat(evaluer(new EtatContrePression.Mesure(0, 999, -1), 0)).isFalse();
        assertThat(evaluer(new EtatContrePression.Mesure(0, 1000, -1), 1)).isTrue();
        assertThat(etat.motif()).isEqualTo(EtatContrePression.Motif.RUNS_ACTIFS);
        assertThat(evaluer(new EtatContrePression.Mesure(0, 800, -1), 120)).isTrue(); // 80 % : pas encore sous la sortie
        assertThat(evaluer(new EtatContrePression.Mesure(0, 799, -1), 130)).isFalse();
    }

    @Test
    void plafondDeProductionsActives() {
        cfg.setPlafondProductionsActives(500);
        assertThat(evaluer(new EtatContrePression.Mesure(0, -1, 500), 0)).isTrue();
        assertThat(etat.motif()).isEqualTo(EtatContrePression.Motif.PRODUCTIONS_ACTIVES);
        assertThat(evaluer(new EtatContrePression.Mesure(0, -1, 399), 120)).isFalse();
    }

    @Test
    void plafondNulIgnore() {
        cfg.setPlafondRunsActifs(0);
        cfg.setPlafondProductionsActives(0);
        assertThat(evaluer(new EtatContrePression.Mesure(0, 10_000_000, 10_000_000), 0)).isFalse();
    }

    @Test
    void laSortieExigeToutesLesMesuresSousLeurSeuil() {
        cfg.setPlafondRunsActifs(1000);
        evaluer(new EtatContrePression.Mesure(70_000, 100, -1), 0);
        assertThat(evaluer(new EtatContrePression.Mesure(0, 900, -1), 120)).isTrue(); // retard revenu, runs encore hauts
        assertThat(evaluer(new EtatContrePression.Mesure(20_000, 100, -1), 130)).isTrue(); // runs revenus, retard encore haut
        assertThat(evaluer(new EtatContrePression.Mesure(0, 100, -1), 140)).isFalse();
    }

    @Test
    void seuilDeSortieAuDessusDeLEntreeRameneALEntree() {
        cfg.setRetardSortieMs(90_000); // mal réglé : la sortie ne peut pas dépasser l'entrée
        evaluer(retard(70_000), 0);
        assertThat(evaluer(retard(65_000), 120)).isTrue();
        assertThat(evaluer(retard(59_000), 130)).isFalse();
    }

    @Test
    void reinitialiserRendLEtatInactif() {
        evaluer(retard(70_000), 0);
        etat.reinitialiser();
        assertThat(etat.active()).isFalse();
        assertThat(etat.motif()).isNull();
    }
}
