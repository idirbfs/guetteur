package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;

import java.time.Instant;

/**
 * Run actif tel que le magasin d'exécution le garde (jamais de secret ni de payload). {@code sauteParOperateur} et
 * {@code details} ne s'écrivent qu'à la création (un run peut naître SKIPPED pour un saut prévu).
 */
public record EtatRun(long id, long productionId, long etapeId, long jobId, JobType type, RunStatus statut, int tentative,
                      Instant debut, Instant fin, String instance, Integer code, String motif,
                      boolean sauteParOperateur, String details) {

    /** Taille maximale de {@code details} (écrit seulement à la création, jamais de secret). */
    public static final int DETAILS_MAX = 500;
}
