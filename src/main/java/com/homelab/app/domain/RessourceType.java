package com.homelab.app.domain;

/** Nature d'une ressource : verrou exclusif (capacité 1) ou quota (capacité N). */
public enum RessourceType {
    MUTEX,
    QUOTA
}
