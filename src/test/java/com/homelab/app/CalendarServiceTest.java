package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarDay;
import com.homelab.app.domain.CalendarKind;
import com.homelab.app.domain.CalendarDayStatus;
import com.homelab.app.scheduler.CalendarService;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.CalendarDayRepository;
import com.homelab.app.repository.CalendarRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Calculs de calendriers (éligibilité, recul sur jour fermé). */
@SpringBootTest
class CalendarServiceTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    @Autowired
    CalendarService calendarService;

    @Autowired
    CalendarRepository calendarRepository;

    @Autowired
    CalendarDayRepository dayRepository;

    @Autowired
    ApplicationRepository applicationRepository;

    @Test
    void closedDayRollsBackToPreviousOpenDay() {
        Application app = applicationRepository.save(newApplication());
        Calendar calendar = new Calendar();
        calendar.setEnvironment(environnementD());
        calendar.setName("cal-test-" + System.nanoTime());
        calendar.setKind(CalendarKind.STANDARD);
        calendar = calendarRepository.save(calendar);

        CalendarDay closed = new CalendarDay();
        closed.setCalendar(calendar);
        closed.setDayDate(LocalDate.of(2026, 1, 5)); // jour fermé
        closed.setStatus(CalendarDayStatus.CLOSED);
        dayRepository.save(closed);

        assertThat(calendarService.isOpen(calendar, LocalDate.of(2026, 1, 5))).isFalse();
        assertThat(calendarService.isOpen(calendar, LocalDate.of(2026, 1, 4))).isTrue(); // non renseigné = ouvert

        LocalDate resolved = calendarService.previousOpenDay(calendar, LocalDate.of(2026, 1, 5));
        assertThat(resolved).isEqualTo(LocalDate.of(2026, 1, 4));
    }

    private Application newApplication() {
        Application app = new Application();
        app.setCode("TEST-CAL-" + System.nanoTime());
        app.setName("Calendriers");
        return app;
    }
}
