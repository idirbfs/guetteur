package com.homelab.app.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "calendar")
public class Calendar {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Environnement propriétaire (facultatif depuis V55) ; le nom est unique globalement. Nul = calendrier global ou partagé. */
    @ManyToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "environment_id", updatable = false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Environment environment;


    /**
     * Environnements autorisés en plus du propriétaire (#281, table calendar_partage). Sans propriétaire ni partage, l'objet
     * est global : utilisable par tous les environnements.
     */
    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(name = "calendar_partage", joinColumns = @JoinColumn(name = "calendar_id"),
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
    @Column(nullable = false, length = 16)
    private CalendarKind kind = CalendarKind.STANDARD;

    /** Calendrier de base pour les calendriers EXCLUSIVE / COMPOSED. */
    @ManyToOne
    @JoinColumn(name = "base_calendar_id")
    private Calendar baseCalendar;

    @Column(columnDefinition = "text")
    private String description;

    public Calendar() {
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public CalendarKind getKind() {
        return kind;
    }

    public void setKind(CalendarKind kind) {
        this.kind = kind;
    }

    public Calendar getBaseCalendar() {
        return baseCalendar;
    }

    public void setBaseCalendar(Calendar baseCalendar) {
        this.baseCalendar = baseCalendar;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }
}
