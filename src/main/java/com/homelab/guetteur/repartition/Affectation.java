package com.homelab.guetteur.repartition;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Qui supervise quoi, publié par le chef dans Redis. {@code membres} : les indices des réplicas vivants au moment du
 * calcul ; {@code hotes} : l'indice propriétaire de chaque hôte.
 */
public record Affectation(long generation, long date, List<Integer> membres, Map<String, Integer> hotes) {

    /**
     * Propriétaire d'un hôte. Un hôte absent (ajouté à la configuration depuis le calcul) va au réplica
     * {@code hash(nom) % membres} : tous les réplicas répondent pareil, en attendant le prochain calcul.
     */
    public int proprietaire(String hote) {
        Integer indice = hotes.get(hote);
        if (indice != null && membres.contains(indice)) {
            return indice;
        }
        return membres.get(Math.floorMod(hote.toLowerCase(Locale.ROOT).hashCode(), membres.size()));
    }
}
