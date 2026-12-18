package com.homelab.guetteur.versionnee;

import java.util.Map;

/**
 * L'état complet d'une application à un instant : {@code fichiers} associe chaque chemin à l'identifiant de sa version ; un
 * fichier absent du lot n'y figure pas. Les dates sont en secondes epoch UTC.
 */
public record Lot(long id, String application, Origine origine, long activation, Statut statut, long creeLe,
        String raison, Map<String, Long> fichiers) {
}
