package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

import java.time.Instant;

/**
 * Ressource partagée entre les jobs d'un environnement (style VTOM) : un run n'est lancé que s'il obtient ses jetons.
 * {@code MUTEX} : capacité 1 ; {@code QUOTA} : capacité N. {@code ttlSecondes} : durée au-delà de laquelle un jeton
 * réservé par un run resté {@code PENDING} est considéré périmé et rendu par le balayage du tick.
 */
@Entity
@Table(name = "ressource")
public class Ressource {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Environnement propriétaire (facultatif depuis V55) ; le nom est unique globalement. Nul = ressource globale ou partagée. */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "environment_id", updatable = false)
    @JsonIgnore
    private Environment environment;
    /**
     * Environnements autorisés en plus du propriétaire (#281, table ressource_partage). Sans propriétaire ni partage, l'objet
     * est global : utilisable par tous les environnements.
     */
    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(name = "ressource_partage", joinColumns = @JoinColumn(name = "ressource_id"),
            inverseJoinColumns = @JoinColumn(name = "environment_id"))
    @JsonIgnore
    private java.util.Set<Environment> partages = new java.util.LinkedHashSet<>();

    public java.util.Set<Environment> getPartages() {
        return partages;
    }

    /** Vrai si l'environnement peut utiliser l'objet : propriétaire, partagé, ou objet global. */
    public boolean utilisablePar(Long environmentId) {
        if (environment == null) {
            return partages.isEmpty() || partages.stream().anyMatch(e -> e.getId().equals(environmentId));
        }
        return environment.getId().equals(environmentId) || partages.stream().anyMatch(e -> e.getId().equals(environmentId));
    }

    /** Vrai si l'objet n'a ni propriétaire ni partage : utilisable partout. */
    public boolean global() {
        return environment == null && partages.isEmpty();
    }


    @Column(nullable = false, length = 128)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 8)
    private RessourceType type;

    @Column(nullable = false)
    private Integer capacite = 1;

    @Column(name = "ttl_secondes", nullable = false)
    private Integer ttlSecondes = 3600;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @PrePersist
    void avantCreation() {
        createdAt = Instant.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    void avantModification() {
        updatedAt = Instant.now();
    }

    public Long getId() { return id; }
    public Environment getEnvironment() { return environment; }
    public void setEnvironment(Environment environment) { this.environment = environment; }
    public Long getEnvironmentId() { return environment == null ? null : environment.getId(); }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public RessourceType getType() { return type; }
    public void setType(RessourceType type) { this.type = type; }
    public Integer getCapacite() { return capacite; }
    public void setCapacite(Integer capacite) { this.capacite = capacite; }
    public Integer getTtlSecondes() { return ttlSecondes; }
    public void setTtlSecondes(Integer ttlSecondes) { this.ttlSecondes = ttlSecondes; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
