package com.homelab.app.domain;

public enum JobType {
    SHELL,
    K8S_JOB,
    HTTP,
    SQL_SCRIPT,
    SSH,
    /** Publication d'un message sur un topic Apache Kafka (connexion KAFKA). */
    MESSAGE,
    EMAIL
}
