package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;

import java.time.Instant;

/** Run actif tel que le magasin d'exécution le garde (jamais de secret ni de payload). */
public record EtatRun(long id, long productionId, long etapeId, long jobId, JobType type, RunStatus statut, int tentative,
                      Instant debut, Instant fin, String instance, Integer code, String motif) {
}
