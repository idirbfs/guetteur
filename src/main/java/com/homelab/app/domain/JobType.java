package com.homelab.app.domain;

public enum JobType {
    SHELL,
    K8S_JOB,
    HTTP,
    SQL_SCRIPT,
    SSH,
    /** Publication d'un message sur un topic Apache Kafka (connexion KAFKA). */
    MESSAGE,
    EMAIL,
    /** Lance la production d'une autre chaîne et attend sa fin (voir {@code SousChaineCible}). */
    SUB_CHAIN,
    SFTP,
    FILE_WATCH,
    /** Script exécuté sur un agent distant à connexion persistante (voir {@code Agent}) ; remis par le serveur, pas par un exécuteur local. */
    AGENT,
    /** Porte logique (ET, OU, XOR, XAND, NON) : évaluée par le moteur à partir de ses prérequis, sans exécuteur ni exécution (voir {@code PorteLogique}). */
    GATE,
    /** Met la production en erreur avec un message (payload {"message":"…"}) : évalué par le moteur sans exécuteur (voir {@code ErreurApplication}). */
    ERREUR_APPLICATION
}
