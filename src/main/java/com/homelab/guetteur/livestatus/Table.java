package com.homelab.guetteur.livestatus;

import java.util.List;
import java.util.Map;
import java.util.Set;

public record Table(String nom, Set<String> colonnes, List<Map<String, Object>> lignes) {
}
