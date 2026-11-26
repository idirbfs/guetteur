package com.homelab.app.execution.moteur;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Moyenne glissante du retard de démarrage (fenêtre courante + précédente), sans Redis. */
class ObservateurRetardDemarrageTest {

    /** Début d'une fenêtre de 10 s (multiple de 10 000 ms depuis l'époque). */
    private static final Instant T = Instant.ofEpochMilli(1_800_000_000_000L);
    private static final long FENETRE = 10_000;

    private final ObservateurRetardDemarrage obs = new ObservateurRetardDemarrage();

    private static Instant a(long ms) {
        return T.plusMillis(ms);
    }

    @Test
    void sansDemarrageLeRetardEstNul() {
        assertThat(obs.retardMoyen(T, FENETRE)).isZero();
    }

    @Test
    void moyenneDeLaFenetreCourante() {
        obs.enregistrer(1000, a(1000), FENETRE);
        obs.enregistrer(3000, a(2000), FENETRE);
        assertThat(obs.retardMoyen(a(5000), FENETRE)).isEqualTo(2000);
    }

    @Test
    void lesDeuxDernieresFenetresComptent() {
        obs.enregistrer(1000, a(1000), FENETRE);
        obs.enregistrer(5000, a(12_000), FENETRE);
        assertThat(obs.retardMoyen(a(15_000), FENETRE)).isEqualTo(3000);
        // fenêtre suivante sans démarrage : seule la précédente reste
        assertThat(obs.retardMoyen(a(25_000), FENETRE)).isEqualTo(5000);
        // deux fenêtres sans démarrage : plus rien
        assertThat(obs.retardMoyen(a(35_000), FENETRE)).isZero();
    }

    @Test
    void uneFenetreAncienneEstOubliee() {
        obs.enregistrer(9000, a(1000), FENETRE);
        obs.enregistrer(1000, a(41_000), FENETRE);
        assertThat(obs.retardMoyen(a(42_000), FENETRE)).isEqualTo(1000);
    }

    @Test
    void retardNegatifCompteZero() {
        obs.enregistrer(-50, a(1000), FENETRE);
        obs.enregistrer(100, a(1000), FENETRE);
        assertThat(obs.retardMoyen(a(1000), FENETRE)).isEqualTo(50);
    }
}
