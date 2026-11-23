package com.homelab.app.execution;

import com.homelab.app.domain.RunStatus;

/**
 * Changement d'état publié par une transition ({@code id} : identifiant ordonné du flux).
 *
 * <p>{@code runId} vaut 0 pour un événement de production ({@code statut} est alors celui de la production).
 * {@code chaineId} (0 = absent) et {@code environnement} (nul = absent) sont facultatifs : un script qui les connaît les
 * écrit dans le flux, sinon le consommateur les résout. Jamais de donnée métier ni de secret.
 */
public record Evenement(String id, long productionId, long runId, RunStatus statut, long chaineId, String environnement) {

    /** Événement sans contexte de chaîne ni d'environnement. */
    public Evenement(String id, long productionId, long runId, RunStatus statut) {
        this(id, productionId, runId, statut, 0, null);
    }

    /** Vrai pour un événement de production (aucun run). */
    public boolean deProduction() {
        return runId == 0;
    }
}
