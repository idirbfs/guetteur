package com.homelab.app.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "calendar")
public class Calendar {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "application_id", nullable = false)
    private Application application;

    /** Environnement de rattachement (V20) ; {@code _OLD_} pour l'existant. Nul toléré pour les anciens écrans. */
    @jakarta.persistence.ManyToOne(fetch = jakarta.persistence.FetchType.EAGER)
    @jakarta.persistence.JoinColumn(name = "environment_id")
    @com.fasterxml.jackson.annotation.JsonIgnore
    private Environment environment;

    public Environment getEnvironment() {
        return environment;
    }

    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    public Long getEnvironmentId() {
        return environment == null ? null : environment.getId();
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
