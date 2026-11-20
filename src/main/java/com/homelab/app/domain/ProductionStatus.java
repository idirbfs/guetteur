package com.homelab.app.domain;

import java.util.EnumSet;
import java.util.Set;

public enum ProductionStatus {
    PENDING,
    RUNNING,
    DONE_OK,
    DONE_KO,
    ABORTED,
    /** Sautée : un lien vers une autre application (ChainLink) n'est pas satisfait ; pas un échec. */
    SKIPPED;

    /** Statuts définitifs d'une production. */
    public static final Set<ProductionStatus> TERMINAUX = EnumSet.of(DONE_OK, DONE_KO, ABORTED, SKIPPED);
}
