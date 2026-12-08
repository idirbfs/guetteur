package com.homelab.guetteur.livestatus;

import java.util.List;

/** {@code total} : nombre de lignes avant Offset et Limit. */
public record Resultat(List<String> colonnes, List<List<Object>> lignes, int total) {
}
