package com.homelab.app.execution;

import java.util.List;
import java.util.Map;

/**
 * Production du magasin telle que l'archiveur la lit : l'état connu ({@link EtatProduction}, {@link EtatRun}) et les champs
 * supplémentaires bruts du hash (instants en ISO-8601), lus seulement s'ils existent. Jamais de secret ni de payload.
 * <p>
 * Champs de production : {@code debut}, {@code fin}, {@code enErreur} ({@code 1}/{@code 0}), {@code messageErreur},
 * {@code parentRun}. Champs de run : {@code finEnregistree}, {@code retardMs}, {@code sortie}, {@code lancementId},
 * {@code agent}, {@code remisLe}, {@code recuLe}, {@code force}, {@code prochainEssai}.
 */
public record ProductionArchivable(EtatProduction production, Map<String, String> champs, List<RunArchivable> runs) {

    /** Run et ses champs supplémentaires. */
    public record RunArchivable(EtatRun run, Map<String, String> champs) {
    }
}
