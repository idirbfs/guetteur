package com.homelab.app;

import com.homelab.app.agent.DecalageHorloge;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Décalage d'horloge d'un agent (spec §7.4) : heure serveur − heure agent, moyenne glissante des 5 dernières mesures,
 * en mémoire et par agent.
 */
class DecalageHorlogeTest {

    private static final Instant T = Instant.parse("2026-11-14T10:00:00Z");

    @Test
    void sansMesureLHeureDeLAgentEstGardee() {
        DecalageHorloge d = new DecalageHorloge();
        assertThat(d.corriger(1L, T)).isEqualTo(T);
    }

    @Test
    void agentEnAvanceDUneHeure() {
        DecalageHorloge d = new DecalageHorloge();
        d.mesurer(1L, T.plus(Duration.ofHours(1)), T);
        assertThat(d.corriger(1L, T.plus(Duration.ofHours(3)))).isEqualTo(T.plus(Duration.ofHours(2)));
    }

    @Test
    void agentEnRetard() {
        DecalageHorloge d = new DecalageHorloge();
        d.mesurer(1L, T.minusSeconds(90), T);
        assertThat(d.corriger(1L, T)).isEqualTo(T.plusSeconds(90));
    }

    @Test
    void moyenneGlissanteDesCinqDernieresMesures() {
        DecalageHorloge d = new DecalageHorloge();
        // décalages successifs : 10, 20, 30, 40, 50, 60 s (serveur en avance sur l'agent)
        for (int i = 1; i <= 6; i++) {
            d.mesurer(1L, T.minusSeconds(10L * i), T);
        }
        // la première mesure (10 s) est sortie de la fenêtre : (20 + 30 + 40 + 50 + 60) / 5 = 40 s
        assertThat(d.corriger(1L, T)).isEqualTo(T.plusSeconds(40));
    }

    @Test
    void moyenneAvantCinqMesures() {
        DecalageHorloge d = new DecalageHorloge();
        d.mesurer(1L, T.minusMillis(100), T);
        d.mesurer(1L, T.minusMillis(300), T);
        assertThat(d.corriger(1L, T)).isEqualTo(T.plusMillis(200));
    }

    @Test
    void chaqueAgentASonDecalage() {
        DecalageHorloge d = new DecalageHorloge();
        d.mesurer(1L, T.plusSeconds(3600), T);
        d.mesurer(2L, T.minusSeconds(60), T);
        assertThat(d.corriger(1L, T)).isEqualTo(T.minusSeconds(3600));
        assertThat(d.corriger(2L, T)).isEqualTo(T.plusSeconds(60));
        assertThat(d.corriger(3L, T)).isEqualTo(T);
    }

    @Test
    void uneMesureIncompleteEstIgnoree() {
        DecalageHorloge d = new DecalageHorloge();
        d.mesurer(1L, null, T);
        d.mesurer(1L, T, null);
        d.mesurer(null, T, T);
        assertThat(d.corriger(1L, T.plusSeconds(5))).isEqualTo(T.plusSeconds(5));
    }
}
