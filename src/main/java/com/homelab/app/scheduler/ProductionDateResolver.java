package com.homelab.app.scheduler;

import com.homelab.app.domain.JobTrigger;
import org.springframework.stereotype.Service;

import java.time.LocalDate;

/**
 * Décide de la date de production logique d'un déclenchement :
 * date de passage (jour réel) + offset (J-1 par défaut), recalée
 * sur le dernier jour ouvert du calendrier le cas échéant.
 */
@Service
public class ProductionDateResolver {

    private final CalendarService calendarService;

    public ProductionDateResolver(CalendarService calendarService) {
        this.calendarService = calendarService;
    }

    public LocalDate resolve(LocalDate fireDate, JobTrigger trigger) {
        int offset = trigger.getProductionDateOffset() != null ? trigger.getProductionDateOffset() : 0;
        LocalDate base = fireDate.plusDays(offset);
        if (trigger.getCalendar() == null) {
            return base;
        }
        // Recaler sur le dernier jour "ouvert" à la date de base
        return calendarService.previousOpenDay(trigger.getCalendar(), base);
    }
}
