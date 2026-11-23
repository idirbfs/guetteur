package com.homelab.app.execution;

import com.homelab.app.domain.ProductionStatus;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Production active telle que le magasin d'exécution la garde (jamais de secret ni de payload). {@code prevueLe} est
 * nul pour une production non anticipée. Une production fille d'une étape SUB_CHAIN porte le run parent qui l'a créée
 * ({@code parentRunId}), la production de ce run et son étape ; ils sont nuls hors fille.
 */
public record EtatProduction(long id, long chaineId, LocalDate date, int occurrence, ProductionStatus statut,
                             int versionChaine, Instant prevueLe, Long parentRunId, Long parentProductionId,
                             Long parentEtapeId) {

    /** Production qui n'est pas la fille d'une sous-chaîne. */
    public EtatProduction(long id, long chaineId, LocalDate date, int occurrence, ProductionStatus statut,
                          int versionChaine, Instant prevueLe) {
        this(id, chaineId, date, occurrence, statut, versionChaine, prevueLe, null, null, null);
    }

    /** Même production avec un autre statut (les champs de la fille sont conservés). */
    public EtatProduction avecStatut(ProductionStatus nouveau) {
        return new EtatProduction(id, chaineId, date, occurrence, nouveau, versionChaine, prevueLe, parentRunId,
                parentProductionId, parentEtapeId);
    }
}
