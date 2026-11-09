package com.homelab.app.domain;

/** Nature d'une connexion : base de données (JDBC), machine distante (SSH) ou serveur de courrier (SMTP). */
public enum ConnexionType {
    JDBC,
    SSH,
    SMTP
}
