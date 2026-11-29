package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Connexion réutilisable d'un environnement. Ne porte JAMAIS de valeur de secret : {@code secretRef}
 * désigne où la lire (variable d'environnement ou {@code nomDuSecret/clé} Kubernetes).
 */
@Entity
@Table(name = "connexion")
public class Connexion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Environnement propriétaire (facultatif depuis V55) ; le nom est unique globalement. Nul = connexion globale ou partagée. */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "environment_id", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Environment environment;

    /**
     * Ancien code du regroupement supprimé (V42), encore accepté comme préfixe de {@code secretRef} pour ne casser
     * aucune connexion existante. Nul pour les connexions créées ensuite ; jamais sérialisé.
     */
    @Column(name = "prefixe_secret_herite", length = 64)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String prefixeSecretHerite;

    public String getPrefixeSecretHerite() {
        return prefixeSecretHerite;
    }

    public void setPrefixeSecretHerite(String prefixeSecretHerite) {
        this.prefixeSecretHerite = prefixeSecretHerite;
    }


    /**
     * Environnements autorisés en plus du propriétaire (#281, table connexion_partage). Sans propriétaire ni partage, l'objet
     * est global : utilisable par tous les environnements.
     */
    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(name = "connexion_partage", joinColumns = @JoinColumn(name = "connexion_id"),
            inverseJoinColumns = @JoinColumn(name = "environment_id"))
    @com.fasterxml.jackson.annotation.JsonIgnore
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

    public Environment getEnvironment() {
        return environment;
    }

    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    public Long getEnvironmentId() {
        return environment == null ? null : environment.getId();
    }

    public String getEnvironmentCode() {
        return environment == null ? null : environment.getCode();
    }

    @Column(nullable = false, length = 128)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 8)
    private ConnexionType type;

    @Column(length = 255)
    private String host;

    private Integer port;

    @Column(length = 128)
    private String username;

    @Column(name = "secret_ref", length = 255)
    private String secretRef;

    /** JSON : {@code url}/{@code driverProps} (JDBC), {@code hostKeySha256}/{@code auth} (SSH), {@code securityProtocol}/{@code saslMechanism}/{@code bootstrapServers}/{@code caPem} (KAFKA) ou {@code starttls}/{@code ssl}/{@code from} (SMTP). */
    @Column(columnDefinition = "text")
    private String options;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Connexion() {
    }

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
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public ConnexionType getType() { return type; }
    public void setType(ConnexionType type) { this.type = type; }
    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }
    public Integer getPort() { return port; }
    public void setPort(Integer port) { this.port = port; }
    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }
    public String getSecretRef() { return secretRef; }
    public void setSecretRef(String secretRef) { this.secretRef = secretRef; }
    public String getOptions() { return options; }
    public void setOptions(String options) { this.options = options; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    @Override
    public String toString() {
        return "Connexion{id=" + id + ", name=" + name + ", type=" + type + "}";
    }
}
