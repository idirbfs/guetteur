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

    /**
     * Rang de la production parmi celles de la même chaîne et de la même date de production : 0 pour la première
     * (CRON, manuel, webhook, lien, sous-chaîne), puis une occurrence de plus à chaque cycle d'un déclencheur CYCLIC.
     * Écrit une seule fois, à la création.
     */
    @Column(nullable = false, updatable = false)
    private int occurrence = 0;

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

    /** Mise en erreur par un job ERREUR_APPLICATION : la production finit DONE_KO même si tous ses runs sont OK. */
    @Column(name = "en_erreur", nullable = false)
    private boolean enErreur = false;

    /** Message du premier job ERREUR_APPLICATION déclenché (variables rendues, secrets masqués). */
    @Column(name = "message_erreur", length = 500)
    private String messageErreur;

    /**
     * Instant du créneau d'une production créée en avance (création anticipée) ; nul sinon. Tant qu'il est dans le futur,
     * la production est « anticipée » : aucun de ses runs ne quitte WAITING et une publication de la chaîne l'annule.
     */
    @Column(name = "scheduled_at", updatable = false)
    private Instant scheduledAt;

    public Production() {
    }

    public Instant getScheduledAt() {
        return scheduledAt;
    }

    public void setScheduledAt(Instant scheduledAt) {
        this.scheduledAt = scheduledAt;
    }

    public boolean isEnErreur() {
        return enErreur;
    }

    public void setEnErreur(boolean enErreur) {
        this.enErreur = enErreur;
    }

    public String getMessageErreur() {
        return messageErreur;
    }

    public void setMessageErreur(String messageErreur) {
        this.messageErreur = messageErreur;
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

    /**
     * Pour une production non persistée (mode redis : l'état vit dans le magasin d'exécution, jamais sauvegardée par JPA).
     * Ne jamais l'appeler sur une entité qui sera sauvegardée : l'identifiant est généré par la base.
     */
    public void setId(Long id) {
        this.id = id;
    }

    public int getOccurrence() {
        return occurrence;
    }

    public void setOccurrence(int occurrence) {
        this.occurrence = occurrence;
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
