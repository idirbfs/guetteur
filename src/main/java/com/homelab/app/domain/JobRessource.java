package com.homelab.app.domain;

import jakarta.persistence.*;

import java.io.Serializable;

/** Ressource consommée par un job : {@code quantite} jetons pendant toute l'exécution d'un run. */
@Entity
@Table(name = "job_ressource")
@IdClass(JobRessource.Cle.class)
public class JobRessource {

    public record Cle(Long jobId, Long ressourceId) implements Serializable {
    }

    @Id
    @Column(name = "job_id")
    private Long jobId;

    @Id
    @Column(name = "ressource_id")
    private Long ressourceId;

    @Column(nullable = false)
    private Integer quantite;

    public JobRessource() {
    }

    public JobRessource(Long jobId, Long ressourceId, Integer quantite) {
        this.jobId = jobId;
        this.ressourceId = ressourceId;
        this.quantite = quantite;
    }

    public Long getJobId() { return jobId; }
    public Long getRessourceId() { return ressourceId; }
    public Integer getQuantite() { return quantite; }
    public void setQuantite(Integer quantite) { this.quantite = quantite; }
}
