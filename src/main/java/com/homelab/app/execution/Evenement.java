package com.homelab.app.execution;

import com.homelab.app.domain.RunStatus;

/** Changement d'état d'un run publié par une transition ({@code id} : identifiant ordonné du flux). */
public record Evenement(String id, long productionId, long runId, RunStatus statut) {
}
