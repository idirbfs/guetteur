package com.homelab.app.scheduler;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Graphe chaîne -> chaîne cible : chemins, cycles, profondeur (pur, sans base). */
class SousChaineGrapheTest {

    private static Map<Long, Set<Long>> graphe(long[]... arcs) {
        Map<Long, Set<Long>> g = new HashMap<>();
        for (long[] a : arcs) {
            g.computeIfAbsent(a[0], k -> new HashSet<>()).add(a[1]);
        }
        return g;
    }

    @Test
    void cheminDirectIndirectEtAbsent() {
        Map<Long, Set<Long>> g = graphe(new long[]{1, 2}, new long[]{2, 3}, new long[]{4, 3});
        assertThat(SousChaineGraphe.chemin(g, 1L, 3L)).contains(List.of(1L, 2L, 3L));
        assertThat(SousChaineGraphe.chemin(g, 1L, 2L)).contains(List.of(1L, 2L));
        assertThat(SousChaineGraphe.chemin(g, 3L, 1L)).isEmpty();
        assertThat(SousChaineGraphe.chemin(g, 4L, 1L)).isEmpty();
    }

    @Test
    void cheminDeLaChaineVersElleMemeEstTrivial() {
        assertThat(SousChaineGraphe.chemin(graphe(), 7L, 7L)).contains(List.of(7L));
    }

    @Test
    void cheminTermineSurUnGrapheCyclique() {
        Map<Long, Set<Long>> g = graphe(new long[]{1, 2}, new long[]{2, 1}, new long[]{2, 3});
        assertThat(SousChaineGraphe.chemin(g, 1L, 3L)).contains(List.of(1L, 2L, 3L));
        assertThat(SousChaineGraphe.chemin(g, 3L, 1L)).isEmpty();
    }

    @Test
    void plusLongCheminEnNombreDArcs() {
        Map<Long, Set<Long>> g = graphe(new long[]{1, 2}, new long[]{2, 3}, new long[]{3, 4}, new long[]{1, 4});
        assertThat(SousChaineGraphe.plusLongChemin(g, 1L)).isEqualTo(3);
        assertThat(SousChaineGraphe.plusLongChemin(g, 3L)).isEqualTo(1);
        assertThat(SousChaineGraphe.plusLongChemin(g, 4L)).isZero();
        assertThat(SousChaineGraphe.plusLongChemin(g, 99L)).isZero();
    }

    @Test
    void plusLongCheminIgnoreLesBouclesSansSeFigerNiExploser() {
        Map<Long, Set<Long>> g = graphe(new long[]{1, 2}, new long[]{2, 1}, new long[]{2, 3});
        assertThat(SousChaineGraphe.plusLongChemin(g, 1L)).isGreaterThanOrEqualTo(2);
    }

    @Test
    void profondeurTotaleCompteAmontEtAval() {
        // 1 -> 2 -> 3 -> 4 -> 5 : passer par 3 = 4 arcs
        Map<Long, Set<Long>> g = graphe(new long[]{1, 2}, new long[]{2, 3}, new long[]{3, 4}, new long[]{4, 5});
        assertThat(SousChaineGraphe.profondeurTotale(g, 3L)).isEqualTo(4);
        assertThat(SousChaineGraphe.profondeurTotale(g, 1L)).isEqualTo(4);
        assertThat(SousChaineGraphe.profondeurTotale(g, 5L)).isEqualTo(4);
        assertThat(SousChaineGraphe.profondeurTotale(graphe(), 9L)).isZero();
    }
}
