package com.homelab.app.execution;

import java.util.List;
import java.util.Map;

/**
 * Production du magasin telle qu'elle est stockée (champs bruts du hash, noms du §5.1 de la conception : {@code chaine},
 * {@code date}, {@code occurrence}, {@code statut}, {@code prevueLe}…) avec ses runs. Lecture seule, sans secret ni payload.
 * Un champ absent ou vide vaut « inconnu » : les lots qui ajoutent des champs au hash n'imposent rien à la lecture.
 */
public record ProductionLue(long id, Map<String, String> champs, List<RunLu> runs) {

    /** Run du magasin (champs bruts du hash : {@code etape}, {@code job}, {@code type}, {@code statut}, {@code debut}…). */
    public record RunLu(long id, Map<String, String> champs) {
    }
}
