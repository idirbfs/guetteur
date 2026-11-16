package com.homelab.app.domain;

import jakarta.persistence.*;

import java.io.Serializable;
import java.time.Instant;

/** Jeton détenu par un run sur une ressource. Écrit seulement par {@code RessourceService}. */
@Entity
@Table(name = "ressource_jeton")
@IdClass(RessourceJeton.Cle.class)
public class RessourceJeton {

    public record Cle(Long runId, Long ressourceId) implements Serializable {
    }

    @Id
    @Column(name = "run_id")
    private Long runId;

    @Id
    @Column(name = "ressource_id")
    private Long ressourceId;

    @Column(nullable = false)
    private Integer quantite;

    @Column(name = "acquis_le", nullable = false)
    private Instant acquisLe;

    public RessourceJeton() {
    }

    public RessourceJeton(Long runId, Long ressourceId, Integer quantite, Instant acquisLe) {
        this.runId = runId;
        this.ressourceId = ressourceId;
        this.quantite = quantite;
        this.acquisLe = acquisLe;
    }

    public Long getRunId() { return runId; }
    public Long getRessourceId() { return ressourceId; }
    public Integer getQuantite() { return quantite; }
    public Instant getAcquisLe() { return acquisLe; }
}
