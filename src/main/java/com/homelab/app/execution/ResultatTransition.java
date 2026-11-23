package com.homelab.app.execution;

/** Issue d'une transition de run : faite, perdue (statut attendu différent) ou run inconnu. */
public enum ResultatTransition {
    FAITE, PERDUE, ABSENTE
}
