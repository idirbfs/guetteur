package com.homelab.app.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/** Échéance d'une application (#268) : heure limite de fin (HEURE) ou durée maximale de chaque occurrence (CYCLE). */
@Entity
@Table(name = "echeance_application")
public class EcheanceApplication {

    public enum Type { HEURE, CYCLE }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "chain_id", nullable = false)
    private Long chainId;

    @Column(nullable = false, length = 120)
    private String libelle;

    @Column(nullable = false, length = 8)
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    private Type type;

    /** HH:mm, heure locale (HEURE). */
    @Column(length = 5)
    private String heure;

    @Column(name = "decalage_jours", nullable = false)
    private int decalageJours;

    @Column(name = "duree_max_ms")
    private Long dureeMaxMs;

    @ManyToOne
    @JoinColumn(name = "calendar_id")
    private Calendar calendrier;

    protected EcheanceApplication() {
    }

    public EcheanceApplication(Long chainId, String libelle, Type type, String heure, int decalageJours, Long dureeMaxMs,
                               Calendar calendrier) {
        this.chainId = chainId;
        this.libelle = libelle;
        this.type = type;
        this.heure = heure;
        this.decalageJours = decalageJours;
        this.dureeMaxMs = dureeMaxMs;
        this.calendrier = calendrier;
    }

    public Long getId() { return id; }
    public Long getChainId() { return chainId; }
    public String getLibelle() { return libelle; }
    public Type getType() { return type; }
    public String getHeure() { return heure; }
    public int getDecalageJours() { return decalageJours; }
    public Long getDureeMaxMs() { return dureeMaxMs; }
    public Calendar getCalendrier() { return calendrier; }
}
