package com.homelab.guetteur.config;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.MonthDay;
import java.util.List;
import java.util.Map;

/** Une période Nagios : plages par jour de semaine, remplacées par les exceptions de date. */
public record PeriodeHoraire(String nom, String alias, Map<DayOfWeek, List<Plage>> jours,
        Map<LocalDate, List<Plage>> dates, Map<MonthDay, List<Plage>> anniversaires) {

    /** En minutes depuis minuit, début compris, fin exclue. */
    public record Plage(int debut, int fin) {
    }

    public static final PeriodeHoraire TOUJOURS = toujours();

    private static PeriodeHoraire toujours() {
        var jours = new java.util.EnumMap<DayOfWeek, List<Plage>>(DayOfWeek.class);
        for (var jour : DayOfWeek.values()) {
            jours.put(jour, List.of(new Plage(0, 24 * 60)));
        }
        return new PeriodeHoraire("24x7", "24x7", jours, Map.of(), Map.of());
    }

    public boolean contient(LocalDateTime instant) {
        var date = instant.toLocalDate();
        var plages = dates.get(date);
        if (plages == null) {
            plages = anniversaires.get(MonthDay.from(date));
        }
        if (plages == null) {
            plages = jours.getOrDefault(date.getDayOfWeek(), List.of());
        }
        int minute = instant.getHour() * 60 + instant.getMinute();
        return plages.stream().anyMatch(p -> minute >= p.debut() && minute < p.fin());
    }
}
