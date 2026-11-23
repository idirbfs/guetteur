package com.homelab.app.execution;

/** Actions d'un opérateur sur une production ({@link MagasinExecutions#agirSurProduction}). */
public enum ActionProduction {
    /** Reprise : les runs en échec (et les SKIPPED de propagation) repartent, la production repasse RUNNING. */
    REPRENDRE,
    /** Relance complète : tous les runs repartent de zéro, la production repasse PENDING. */
    RELANCER,
    /** Arrêt : tous les runs actifs ABORTED, la production ABORTED, ajoutée au flux d'archivage. */
    ARRETER
}
