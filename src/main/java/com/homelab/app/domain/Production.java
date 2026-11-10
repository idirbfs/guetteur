package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;
import java.time.LocalDate;

/** Le fil d'une chaîne pour une date de production donnée. */
@Entity
@Table(name = "production")
public class Production {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "chain_id", nullable = false)
    private Chain chain;

    /** Date de production logique (souvent J-1). */
    @Column(name = "date_production", nullable = false)
    private LocalDate dateProduction;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ProductionStatus status = ProductionStatus.PENDING;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    /**
     * Run de l'étape SUB_CHAIN qui a créé cette production (nul : déclencheur, ou production adoptée).
     * Écrit une seule fois, à la création.
     */
    @Column(name = "parent_run_id", updatable = false)
    private Long parentRunId;

    public Production() {
    }

    public Long getParentRunId() {
        return parentRunId;
    }

    public void setParentRunId(Long parentRunId) {
        this.parentRunId = parentRunId;
    }

    public Long getId() {
        return id;
    }

    public Chain getChain() {
        return chain;
    }

    public void setChain(Chain chain) {
        this.chain = chain;
    }

    public LocalDate getDateProduction() {
        return dateProduction;
    }

    public void setDateProduction(LocalDate dateProduction) {
        this.dateProduction = dateProduction;
    }

    public ProductionStatus getStatus() {
        return status;
    }

    public void setStatus(ProductionStatus status) {
        this.status = status;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public void setEndedAt(Instant endedAt) {
        this.endedAt = endedAt;
    }
}
