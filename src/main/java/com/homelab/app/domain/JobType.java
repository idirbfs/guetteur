package com.homelab.app.domain;

public enum JobType {
    SHELL,
    K8S_JOB,
    HTTP,
    SQL_SCRIPT,
    SSH,
    /** Lance la production d'une autre chaîne et attend sa fin (voir {@code SousChaineCible}). */
    SUB_CHAIN
}
