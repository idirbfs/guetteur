package com.homelab.app.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** Brouillon de conception d'une chaîne pour un auteur : instantané JSON de l'éditeur et version publiée dont il part. */
@Entity
@Table(name = "chain_draft")
public class ChainDraft {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chain_id", nullable = false)
    private Long chainId;

    @Column(nullable = false, length = 128)
    private String owner;

    @Column(name = "base_version", nullable = false)
    private Long baseVersion;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    @Column(name = "saved_at", nullable = false)
    private Instant savedAt;

    public ChainDraft() {
    }

    public ChainDraft(Long chainId, String owner) {
        this.chainId = chainId;
        this.owner = owner;
    }

    public Long getId() { return id; }
    public Long getChainId() { return chainId; }
    public String getOwner() { return owner; }
    public Long getBaseVersion() { return baseVersion; }
    public void setBaseVersion(Long baseVersion) { this.baseVersion = baseVersion; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public Instant getSavedAt() { return savedAt; }
    public void setSavedAt(Instant savedAt) { this.savedAt = savedAt; }
}
