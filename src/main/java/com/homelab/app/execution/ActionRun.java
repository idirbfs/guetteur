package com.homelab.app.execution;

/** Actions d'un opérateur sur un run, exécutées par un script du magasin ({@link MagasinExecutions#agirSurRun}). */
public enum ActionRun {
    /** WAITING ou PENDING -> HELD. */
    MAINTENIR,
    /** HELD -> WAITING. */
    LIBERER,
    /** WAITING, PENDING ou HELD -> SKIPPED « sauté par l'opérateur » (compte comme terminé OK pour l'aval). */
    SAUTER,
    /** WAITING, PENDING, RUNNING ou HELD -> ABORTED. */
    ARRETER,
    /** DONE_KO ou ABORTED -> DONE_OK ; les SKIPPED de propagation repartent, la production close est rouverte. */
    FORCER_OK,
    /** Écriture directe du statut (DONE_OK, DONE_KO, RUNNING ou WAITING) depuis n'importe quel statut. */
    DEFINIR
}
