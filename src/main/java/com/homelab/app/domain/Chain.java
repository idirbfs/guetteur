package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

@Entity
@Table(name = "chain")
public class Chain {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "application_id", nullable = false)
    private Application application;

    @Column(nullable = false, length = 128)
    private String name;

    /** Environnement de l'application (V20) ; {@code _OLD_} pour les chaînes migrées, défaut posé par {@code ChainRepository.save}. */
    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "environment_id", nullable = false)
    @JsonIgnore
    private Environment environment;

    /** Étiquette : ancien code d'application (regroupement disparu comme niveau). */
    @Column(length = 64)
    private String groupe;

    /**
     * Position dans le graphe de l'environnement. Jamais écrite par un {@code save} (updatable = false) :
     * seule la requête ciblée {@code ChainRepository.positionner} les change (comme {@code version}).
     */
    @Column(name = "env_x", updatable = false)
    private Double envX;

    @Column(name = "env_y", updatable = false)
    private Double envY;

    @Column(columnDefinition = "text")
    private String description;

    /**
     * Version de conception. Jamais écrite par un {@code save} (updatable = false) : une entité lue
     * avant une publication concurrente ferait sinon reculer la version. Elle ne change que par les
     * requêtes ciblées de {@code ChainRepository} (bumpVersion, compareAndBump).
     */
    @Column(nullable = false, updatable = false)
    private Long version = 0L;

    public Chain() {
    }

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Application getApplication() {
        return application;
    }

    public void setApplication(Application application) {
        this.application = application;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Environment getEnvironment() {
        return environment;
    }

    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    /** Identifiant de l'environnement (sans charger la relation paresseuse). */
    public Long getEnvironmentId() {
        return environment == null ? null : environment.getId();
    }

    /**
     * Code de l'environnement : la portée d'un droit d'environnement est {@code ENV:<code>} ; l'interface le lit ici pour
     * reconnaître ce droit sans deviner. Relation chargée avec la chaîne (pas de chargement paresseux hors session).
     */
    public String getEnvironmentCode() {
        return environment == null ? null : environment.getCode();
    }

    public String getGroupe() {
        return groupe;
    }

    public void setGroupe(String groupe) {
        this.groupe = groupe;
    }

    public Double getEnvX() {
        return envX;
    }

    public Double getEnvY() {
        return envY;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }
}
