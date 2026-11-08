package com.homelab.app.repository;

import com.homelab.app.domain.CalendarOpening;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface CalendarOpeningRepository extends JpaRepository<CalendarOpening, Long> {

    List<CalendarOpening> findByCalendarId(Long calendarId);

    List<CalendarOpening> findByCalendarIdAndJourBetween(Long calendarId, LocalDate debut, LocalDate fin);

    Optional<CalendarOpening> findByCalendarIdAndJour(Long calendarId, LocalDate jour);

    boolean existsByCalendarId(Long calendarId);

    void deleteByCalendarId(Long calendarId);
}
