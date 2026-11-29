package com.homelab.app.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** Brouillon de conception d'un environnement, un par auteur (#276) ; contenu = instantané JSON de l'éditeur du front. */
@Entity
@Table(name = "environment_draft")
public class EnvironmentDraft {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String owner;

    @Column(name = "base_version", nullable = false)
    private Long baseVersion;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    protected EnvironmentDraft() {
    }

    public EnvironmentDraft(Long environmentId, String owner) {
        this.environmentId = environmentId;
        this.owner = owner;
    }

    public Long getEnvironmentId() { return environmentId; }
    public String getOwner() { return owner; }
    public Long getBaseVersion() { return baseVersion; }
    public String getContent() { return content; }
    public Instant getSavedAt() { return savedAt; }

    public void enregistrer(long baseVersion, String content, Instant savedAt) {
        this.baseVersion = baseVersion;
        this.content = content;
        this.savedAt = savedAt;
    }
}
