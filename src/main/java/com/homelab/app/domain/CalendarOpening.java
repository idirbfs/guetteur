package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.Instant;

/** Projection matérialisée du calendrier [N-365, N+366] : le moteur lit, il ne calcule plus. */
@Entity
@Table(name = "calendar_opening")
public class CalendarOpening {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "calendar_id", nullable = false)
    private Long calendarId;

    @Column(name = "jour", nullable = false)
    private LocalDate jour;

    @Enumerated(EnumType.STRING)
    @Column(name = "jour_etat", nullable = false, length = 8)
    private CalendarDayStatus jourEtat;

    @Column(length = 128)
    private String label;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public CalendarOpening() {
    }

    public Long getId() {
        return id;
    }

    public Long getCalendarId() {
        return calendarId;
    }

    public void setCalendarId(Long calendarId) {
        this.calendarId = calendarId;
    }

    public LocalDate getJour() {
        return jour;
    }

    public void setJour(LocalDate jour) {
        this.jour = jour;
    }

    public CalendarDayStatus getJourEtat() {
        return jourEtat;
    }

    public void setJourEtat(CalendarDayStatus jourEtat) {
        this.jourEtat = jourEtat;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
