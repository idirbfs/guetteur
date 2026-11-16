package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Saut prévu d'une étape pour une date de production à venir (la production n'existe pas encore) : consommé à la
 * création de la production, dont le run de l'étape naît sauté par l'opérateur.
 */
@Entity
@Table(name = "saut_etape_prevu")
public class SautEtapePrevu {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chain_step_id", nullable = false)
    private Long chainStepId;

    @Column(name = "date_production", nullable = false)
    private LocalDate dateProduction;

    @Column(name = "created_by", length = 128)
    private String createdBy;

    @Column(name = "created_at", nullable = false, insertable = false, updatable = false)
    private Instant createdAt;

    public SautEtapePrevu() {
    }

    public SautEtapePrevu(Long chainStepId, LocalDate dateProduction, String createdBy) {
        this.chainStepId = chainStepId;
        this.dateProduction = dateProduction;
        this.createdBy = createdBy;
    }

    public Long getId() { return id; }
    public Long getChainStepId() { return chainStepId; }
    public LocalDate getDateProduction() { return dateProduction; }
    public String getCreatedBy() { return createdBy; }
    public Instant getCreatedAt() { return createdAt; }
}
