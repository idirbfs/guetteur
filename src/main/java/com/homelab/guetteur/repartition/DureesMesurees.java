package com.homelab.guetteur.repartition;

import java.util.HashMap;
import java.util.Map;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** La durée de chaque contrôle, lue dans les états sauvegardés ({@code execution_time}, en secondes). */
public final class DureesMesurees {

    private DureesMesurees() {
    }

    /**
     * @param etats ce que {@code Sauvegarde} écrit : clé « hôte\nservice » (service vide pour un hôte), état en JSON. Les
     *        clés des réglages généraux (qui commencent par {@code \u0001}) et les états illisibles sont ignorés.
     */
    public static Map<String, Double> de(Map<String, String> etats) {
        var durees = new HashMap<String, Double>();
        etats.forEach((cle, json) -> {
            if (cle.startsWith("\u0001")) {
                return;
            }
            try {
                var valeurs = JsonMapper.shared().readValue(json, new TypeReference<Map<String, Object>>() { });
                if (valeurs.get("execution_time") instanceof Number n && n.doubleValue() > 0) {
                    durees.put(cle, n.doubleValue());
                }
            } catch (RuntimeException e) {
                // un état illisible n'empêche pas de répartir : ce contrôle coûtera le plancher
            }
        });
        return durees;
    }
}
