package com.homelab.app.securite;

import jakarta.persistence.*;

/** Ligne unique (id = 1) : compteur de version de la sécurité. Accès via {@link VersionSecuriteRepository}. */
@Entity
@Table(name = "securite_version")
public class VersionSecurite {

    @Id
    private Integer id;

    @Column(nullable = false)
    private long version;

    protected VersionSecurite() {
    }
}
