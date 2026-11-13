package com.homelab.app.scheduler.run;

import com.homelab.app.domain.DependencyCondition;

/**
 * Une dépendance de chaîne réduite à ce que l'avancement lit (identifiants, condition, prérequis retiré), obtenue sans
 * charger les entités liées : l'évaluation d'une étape ne doit pas coûter des dizaines de requêtes.
 */
public record DependanceLegere(Long chaineId, Long etapeId, Long prerequisId, DependencyCondition condition,
                               boolean prerequisRetire) {
}
