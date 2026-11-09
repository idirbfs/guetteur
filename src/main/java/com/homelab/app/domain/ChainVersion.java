package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;

/** Instantané JSON d'une chaîne à un numéro de version donné. */
@Entity
@Table(name = "chain_version")
public class ChainVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chain_id", nullable = false)
    private Long chainId;

    @Column(nullable = false)
    private Long numero;

    @Column(nullable = false, columnDefinition = "text")
    private String snapshot;

    @Column(length = 64)
    private String who;

    @Column(length = 500)
    private String comment;

    @Column(nullable = false, length = 16)
    private String status = "PUBLISHED";

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public ChainVersion() {
    }

    public ChainVersion(Long chainId, Long numero, String snapshot, String who, String comment,
                        String status, Instant createdAt) {
        this.chainId = chainId;
        this.numero = numero;
        this.snapshot = snapshot;
        this.who = who;
        this.comment = comment;
        this.status = status;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public Long getChainId() {
        return chainId;
    }

    public Long getNumero() {
        return numero;
    }

    public String getSnapshot() {
        return snapshot;
    }

    public String getWho() {
        return who;
    }

    public String getComment() {
        return comment;
    }

    public String getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
