package com.homelab.app.scheduler.limites;

import java.time.Instant;

/**
 * Contre-pression globale du moteur (#259) : vrai quand le moteur est en retard et que les créneaux CYCLIC doivent être
 * ignorés. Consultée au début de chaque passage de création des productions ; absente (mode postgres) = jamais active.
 */
public interface ContrePression {

    /** État à {@code maintenant} (mesure au besoin) ; toujours faux quand la fonction est désactivée. */
    boolean active(Instant maintenant);
}
