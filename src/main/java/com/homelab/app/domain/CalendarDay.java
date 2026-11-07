package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.LocalDate;

@Entity
@Table(name = "calendar_day", uniqueConstraints = @UniqueConstraint(columnNames = {"calendar_id", "day_date"}))
public class CalendarDay {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "calendar_id", nullable = false)
    private Calendar calendar;

    @Column(name = "day_date", nullable = false)
    private LocalDate dayDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private CalendarDayStatus status = CalendarDayStatus.OPEN;

    /** Motif de fermeture/exclusion : "Férié", "Inventaire", "Relâche"... */
    @Column(length = 128)
    private String label;

    public CalendarDay() {
    }

    public Long getId() {
        return id;
    }

    public Calendar getCalendar() {
        return calendar;
    }

    public void setCalendar(Calendar calendar) {
        this.calendar = calendar;
    }

    public LocalDate getDayDate() {
        return dayDate;
    }

    public void setDayDate(LocalDate dayDate) {
        this.dayDate = dayDate;
    }

    public CalendarDayStatus getStatus() {
        return status;
    }

    public void setStatus(CalendarDayStatus status) {
        this.status = status;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }
}
