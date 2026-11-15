package com.homelab.app.domain;

public enum ProductionStatus {
    PENDING,
    RUNNING,
    DONE_OK,
    DONE_KO,
    ABORTED,
    /** Sautée : un lien vers une autre application (ChainLink) n'est pas satisfait ; pas un échec. */
    SKIPPED
}
