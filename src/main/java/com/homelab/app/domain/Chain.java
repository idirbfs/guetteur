package com.homelab.app.domain;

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
