package com.homelab.app.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** Proposition de mise en production : brouillon figé d'un éditeur, en attente d'un titulaire du droit MEP. */
@Entity
@Table(name = "chain_proposal")
public class ChainProposal {

    public enum Statut { PROPOSED, WITHDRAWN, REJECTED, PUBLISHED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chain_id", nullable = false)
    private Long chainId;

    @Column(nullable = false, length = 128)
    private String author;

    @Column(name = "base_version", nullable = false)
    private Long baseVersion;

    @Column(nullable = false, columnDefinition = "text")
    private String content;

    @Column(length = 500)
    private String comment;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private Statut status = Statut.PROPOSED;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "decided_by", length = 128)
    private String decidedBy;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "decision_comment", length = 500)
    private String decisionComment;

    @Column(name = "published_version")
    private Long publishedVersion;

    /** Dernière vérification externe : liste JSON de contrôles et date (null : jamais vérifiée). */
    @Column(columnDefinition = "text")
    private String checks;

    @Column(name = "checked_at")
    private Instant checkedAt;

    public ChainProposal() {
    }

    public ChainProposal(Long chainId, String author, Long baseVersion, String content, String comment, Instant createdAt) {
        this.chainId = chainId;
        this.author = author;
        this.baseVersion = baseVersion;
        this.content = content;
        this.comment = comment;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public Long getChainId() { return chainId; }
    public String getAuthor() { return author; }
    public Long getBaseVersion() { return baseVersion; }
    public String getContent() { return content; }
    public String getComment() { return comment; }
    public Statut getStatus() { return status; }
    public void setStatus(Statut status) { this.status = status; }
    public Instant getCreatedAt() { return createdAt; }
    public String getDecidedBy() { return decidedBy; }
    public Instant getDecidedAt() { return decidedAt; }
    public String getDecisionComment() { return decisionComment; }
    public Long getPublishedVersion() { return publishedVersion; }
    public String getChecks() { return checks; }
    public Instant getCheckedAt() { return checkedAt; }

    public void enregistrerVerification(String controlesJson, Instant quand) {
        this.checks = controlesJson;
        this.checkedAt = quand;
    }

    /** Décision (retrait, refus, publication) : qui, quand, motif et version produite. */
    public void decider(Statut statut, String qui, Instant quand, String motif, Long version) {
        this.status = statut;
        this.decidedBy = qui;
        this.decidedAt = quand;
        this.decisionComment = motif;
        this.publishedVersion = version;
    }
}
