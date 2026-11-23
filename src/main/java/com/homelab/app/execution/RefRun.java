package com.homelab.app.execution;

/** Référence d'un run (production et run) : file d'attente d'une ressource, retries à réserver. */
public record RefRun(long productionId, long runId) {
}
