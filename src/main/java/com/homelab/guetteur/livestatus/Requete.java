package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.modele.Periode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

public record Requete(String table, List<String> colonnes, Predicate<Map<String, Object>> filtre, List<Stat> stats,
        Set<String> colonnesCitees, Map<String, String> entetes, Periode periode) implements Demande {
}
