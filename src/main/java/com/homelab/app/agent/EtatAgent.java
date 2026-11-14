package com.homelab.app.agent;

/**
 * État affiché d'un agent (spec §8.3), calculé par {@link AgentService#etat}. L'ordre des constantes est celui des
 * priorités : la première condition vraie l'emporte.
 */
public enum EtatAgent {
    /** Jamais connecté : aucune version annoncée. */
    JAMAIS_VU,
    /** Suspendu par un opérateur (prioritaire sur les états suivants). */
    SUSPENDU,
    /** Protocole annoncé différent du protocole supporté : la session a été refusée puis fermée. */
    INCOMPATIBLE,
    /** Aucune réplique connectée, ou dernier contact trop ancien. */
    HORS_LIGNE,
    /** En ligne mais version en retard sur les autres agents, ou nombre maximal de runs atteint. */
    A_SURVEILLER,
    /** En ligne et sans réserve. */
    EN_LIGNE
}
