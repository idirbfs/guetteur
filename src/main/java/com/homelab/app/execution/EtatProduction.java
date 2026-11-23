package com.homelab.app.execution;

import com.homelab.app.domain.ProductionStatus;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Production active telle que le magasin d'exécution la garde (jamais de secret ni de payload). {@code prevueLe} est
 * nul pour une production non anticipée.
 */
public record EtatProduction(long id, long chaineId, LocalDate date, int occurrence, ProductionStatus statut,
                             int versionChaine, Instant prevueLe) {
}
