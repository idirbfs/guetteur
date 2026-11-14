package com.homelab.app.agent;

/**
 * L'état de suspension d'un agent vient de changer. Publié par {@link AgentService} DANS la transaction qui modifie
 * l'agent : un consommateur doit être un {@code @TransactionalEventListener(phase = AFTER_COMMIT, fallbackExecution =
 * true)} (jamais un {@code @EventListener} simple, qui s'exécuterait avant le commit). Une transaction annulée ne
 * livre rien.
 */
public record AgentSuspensionChangee(Long agentId, boolean suspendu) {
}
