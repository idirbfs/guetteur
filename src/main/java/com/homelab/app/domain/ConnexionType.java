package com.homelab.app.domain;

/** Nature d'une connexion : base de données (JDBC) ou machine distante (SSH). */
public enum ConnexionType {
    JDBC,
    SSH
}
