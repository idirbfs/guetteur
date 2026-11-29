package com.homelab.app.domain;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Proposition de conception d'un environnement (#276) : le brouillon d'environnement figé et les propositions d'application
 * créées en même temps depuis les brouillons de l'auteur. Chaque proposition d'application suit son propre cycle (vérifier,
 * publier, refuser).
 */
@Entity
@Table(name = "environment_proposal")
public class EnvironmentProposal {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String author;

    @Column(name = "base_version", nullable = false)
    private Long baseVersion;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    @Column(length = 500)
    private String comment;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @ElementCollection
    @CollectionTable(name = "environment_proposal_chain", joinColumns = @JoinColumn(name = "environment_proposal_id"))
    @Column(name = "chain_proposal_id")
    private List<Long> chainProposalIds = new ArrayList<>();

    protected EnvironmentProposal() {
    }

    public EnvironmentProposal(Long environmentId, String author, Long baseVersion, String content, String comment,
                               Instant createdAt, List<Long> chainProposalIds) {
        this.environmentId = environmentId;
        this.author = author;
        this.baseVersion = baseVersion;
        this.content = content;
        this.comment = comment;
        this.createdAt = createdAt;
        this.chainProposalIds = new ArrayList<>(chainProposalIds);
    }

    public Long getId() { return id; }
    public Long getEnvironmentId() { return environmentId; }
    public String getAuthor() { return author; }
    public Long getBaseVersion() { return baseVersion; }
    public String getContent() { return content; }
    public String getComment() { return comment; }
    public Instant getCreatedAt() { return createdAt; }
    public List<Long> getChainProposalIds() { return chainProposalIds; }
}
