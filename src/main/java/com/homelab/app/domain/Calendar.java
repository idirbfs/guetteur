package com.homelab.app.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "calendar")
public class Calendar {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Environnement propriétaire (V42, obligatoire) : le nom du calendrier y est unique. */
    @ManyToOne(fetch = FetchType.EAGER, optional = false)
    @JoinColumn(name = "environment_id", nullable = false)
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
