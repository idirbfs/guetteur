package com.homelab.app.agent;

/**
 * Le jeton d'un agent vient d'être régénéré (l'ancien est refusé) : la session en cours doit être fermée. Publié par
 * {@link AgentService} DANS la transaction qui change l'empreinte ; même règle de consommation que
 * {@link AgentSuspensionChangee} ({@code @TransactionalEventListener(phase = AFTER_COMMIT, fallbackExecution = true)}).
 * Ne porte ni le jeton ni son empreinte.
 */
public record AgentJetonRegenere(Long agentId) {
}
