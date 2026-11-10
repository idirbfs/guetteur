package com.homelab.app.scheduler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Calculs purs sur le graphe « chaîne -> chaînes cibles de ses étapes SUB_CHAIN » (identifiants de chaînes) :
 * chemins (détection de cycle) et profondeur d'imbrication. Aucun accès à la base.
 */
final class SousChaineGraphe {

    private SousChaineGraphe() {
    }

    /**
     * Plus court chemin de {@code depart} à {@code arrivee} (les deux inclus), s'il existe. De la chaîne à
     * elle-même : le chemin trivial {@code [depart]} (utile pour « une chaîne qui se cible elle-même »).
     */
    static Optional<List<Long>> chemin(Map<Long, Set<Long>> arcs, Long depart, Long arrivee) {
        if (depart.equals(arrivee)) {
            return Optional.of(List.of(depart));
        }
        Map<Long, Long> parent = new HashMap<>();
        Deque<Long> file = new ArrayDeque<>();
        Set<Long> vus = new HashSet<>();
        file.add(depart);
        vus.add(depart);
        while (!file.isEmpty()) {
            Long courant = file.poll();
            for (Long suivant : arcs.getOrDefault(courant, Set.of())) {
                if (!vus.add(suivant)) {
                    continue;
                }
                parent.put(suivant, courant);
                if (suivant.equals(arrivee)) {
                    List<Long> chemin = new ArrayList<>();
                    for (Long n = arrivee; n != null; n = parent.get(n)) {
                        chemin.add(n);
                    }
                    Collections.reverse(chemin);
                    return Optional.of(chemin);
                }
                file.add(suivant);
            }
        }
        return Optional.empty();
    }

    /** Longueur, en arcs, du plus long chemin partant de {@code depart} (les boucles sont ignorées). */
    static int plusLongChemin(Map<Long, Set<Long>> arcs, Long depart) {
        return plusLong(arcs, depart, new HashMap<>(), new HashSet<>());
    }

    private static int plusLong(Map<Long, Set<Long>> arcs, Long noeud, Map<Long, Integer> memo, Set<Long> enCours) {
        Integer connu = memo.get(noeud);
        if (connu != null) {
            return connu;
        }
        enCours.add(noeud);
        int meilleur = 0;
        for (Long suivant : arcs.getOrDefault(noeud, Set.of())) {
            if (!enCours.contains(suivant)) { // un arc de retour (cycle) ne compte pas : le cycle est signalé à part
                meilleur = Math.max(meilleur, 1 + plusLong(arcs, suivant, memo, enCours));
            }
        }
        enCours.remove(noeud);
        memo.put(noeud, meilleur);
        return meilleur;
    }

    /** Plus long chemin du graphe qui passe par {@code chaine} : chemin amont qui y arrive + chemin aval qui en part. */
    static int profondeurTotale(Map<Long, Set<Long>> arcs, Long chaine) {
        return plusLongChemin(inverse(arcs), chaine) + plusLongChemin(arcs, chaine);
    }

    static Map<Long, Set<Long>> inverse(Map<Long, Set<Long>> arcs) {
        Map<Long, Set<Long>> inverse = new HashMap<>();
        arcs.forEach((de, vers) -> vers.forEach(v -> inverse.computeIfAbsent(v, k -> new HashSet<>()).add(de)));
        return inverse;
    }
}
