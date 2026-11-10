package com.homelab.app.domain;

/** Nature d'une connexion : base de données (JDBC), machine distante (SSH) ou cluster Apache Kafka (KAFKA). */
public enum ConnexionType {
    JDBC,
    SSH,
    KAFKA
}
