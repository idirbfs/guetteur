package com.homelab.guetteur.livestatus;

import java.util.Map;
import java.util.function.Predicate;

/** {@code agregat} nul : comptage des lignes qui passent {@code filtre} ; sinon sum, min, max ou avg de {@code colonne}. */
public record Stat(String agregat, String colonne, Predicate<Map<String, Object>> filtre) {
}
