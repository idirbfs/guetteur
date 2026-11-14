package com.homelab.app.tempsreel;

/**
 * Consommateur local d'événements temps réel autre que les navigateurs (aujourd'hui : les agents d'exécution).
 * Interface minimale qui évite la dépendance circulaire entre {@code RelaisOutbox} et {@code AgentRegistry} : le
 * relais lit l'outbox dès que cette réplique a au moins un client, UI ou non.
 */
public interface ClientsLocaux {

    /** Nombre de clients de ce type connectés à cette réplique. */
    int nombre();
}
