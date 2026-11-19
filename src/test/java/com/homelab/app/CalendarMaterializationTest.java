package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarDay;
import com.homelab.app.domain.CalendarDayStatus;
import com.homelab.app.domain.CalendarKind;
import com.homelab.app.scheduler.CalendarService;
import com.homelab.app.scheduler.material.CalendarMaterializationService;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.CalendarDayRepository;
import com.homelab.app.repository.CalendarOpeningRepository;
import com.homelab.app.repository.CalendarRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Jalon 2 — matérialisation : le moteur LIT calendar_opening, il ne calcule plus. */
@SpringBootTest
class CalendarMaterializationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    @Autowired CalendarMaterializationService materializer;
    @Autowired CalendarService calendarService;
    @Autowired CalendarRepository calendarRepository;
    @Autowired CalendarDayRepository dayRepository;
    @Autowired CalendarOpeningRepository openingRepository;
    @Autowired ApplicationRepository applicationRepository;

    @Test
    void jourFerrmeEstMaterialiseEtPreviousOpenDayLit() {
        Application app = applicationRepository.save(newApplication());
        Calendar calendar = calendarRepository.save(newCalendar(app));

        CalendarDay closed = new CalendarDay();
        closed.setCalendar(calendar);
        closed.setDayDate(LocalDate.of(2026, 1, 5));
        closed.setStatus(CalendarDayStatus.CLOSED);
        dayRepository.save(closed);

        // (re)génération
        materializer.materialize(calendar);

        // la ligne 2026-01-06 existe EXPLICITEMENT dans la table (plus d'ouverture à la volée)
        var row = openingRepository.findByCalendarIdAndJour(calendar.getId(), LocalDate.of(2026, 1, 6));
        assertThat(row).isPresent();
        assertThat(row.get().getJourEtat()).isEqualTo(CalendarDayStatus.OPEN);
        assertThat(openingRepository.findByCalendarIdAndJour(calendar.getId(), LocalDate.of(2026, 1, 5)))
                .isPresent();

        // le moteur lit la table
        assertThat(calendarService.isOpen(calendar, LocalDate.of(2026, 1, 5))).isFalse();
        assertThat(calendarService.isOpen(calendar, LocalDate.of(2026, 1, 6))).isTrue();
        // recul sur jour fermé : résolu depuis la table matérialisée
        assertThat(calendarService.previousOpenDay(calendar, LocalDate.of(2026, 1, 5)))
                .isEqualTo(LocalDate.of(2026, 1, 4));
    }

    private Application newApplication() {
        Application app = new Application();
        app.setCode("MAT-" + System.nanoTime());
        app.setName("Calendriers matérialisés");
        return app;
    }

    private Calendar newCalendar(Application app) {
        Calendar c = new Calendar();
        c.setEnvironment(environnementD());
        c.setName("cal-" + System.nanoTime());
        c.setKind(CalendarKind.STANDARD);
        return c;
    }
}
