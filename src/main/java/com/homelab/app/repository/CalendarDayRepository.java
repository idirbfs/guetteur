package com.homelab.app.repository;

import com.homelab.app.domain.CalendarDay;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface CalendarDayRepository extends JpaRepository<CalendarDay, Long> {

    List<CalendarDay> findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(Long calendarId, LocalDate start, LocalDate end);

    Optional<CalendarDay> findByCalendarIdAndDayDate(Long calendarId, LocalDate dayDate);
}
