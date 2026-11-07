package com.homelab.app.web;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/calendars")
public class CalendarController {

    public record CalendarRequest(@NotNull Long applicationId, @NotBlank String name, CalendarKind kind,
                                  Long baseCalendarId, String description) {
    }

    public record CalendarDayRequest(@NotNull LocalDate dayDate, @NotNull CalendarDayStatus status, String label) {
    }

    private final CalendarRepository calendarRepository;
    private final CalendarDayRepository dayRepository;
    private final ApplicationRepository applicationRepository;

    public CalendarController(CalendarRepository calendarRepository, CalendarDayRepository dayRepository,
                              ApplicationRepository applicationRepository) {
        this.calendarRepository = calendarRepository;
        this.dayRepository = dayRepository;
        this.applicationRepository = applicationRepository;
    }

    // ---- Calendriers ----

    @GetMapping
    public List<Calendar> list(@RequestParam(required = false) Long applicationId) {
        if (applicationId != null) {
            return calendarRepository.findByApplicationIdOrderByName(applicationId);
        }
        return calendarRepository.findAll();
    }

    @GetMapping("/{id}")
    public Calendar get(@PathVariable Long id) {
        return find(id);
    }

    @PostMapping
    public Calendar create(@Valid @RequestBody CalendarRequest req) {
        Calendar calendar = new Calendar();
        calendar.setApplication(applicationRepository.findById(req.applicationId())
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + req.applicationId())));
        calendar.setName(req.name());
        calendar.setKind(req.kind() != null ? req.kind() : CalendarKind.STANDARD);
        applyBase(calendar, req);
        calendar.setDescription(req.description());
        return calendarRepository.save(calendar);
    }

    @PutMapping("/{id}")
    public Calendar update(@PathVariable Long id, @Valid @RequestBody CalendarRequest req) {
        Calendar calendar = find(id);
        calendar.setName(req.name());
        if (req.kind() != null) {
            calendar.setKind(req.kind());
        }
        applyBase(calendar, req);
        calendar.setDescription(req.description());
        return calendarRepository.save(calendar);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id) {
        dayRepository.deleteAll(dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id, LocalDate.MIN, LocalDate.MAX));
        calendarRepository.deleteById(id);
    }

    private void applyBase(Calendar calendar, CalendarRequest req) {
        if (req.baseCalendarId() != null) {
            calendar.setBaseCalendar(find(req.baseCalendarId()));
        } else {
            calendar.setBaseCalendar(null);
        }
    }

    // ---- Jours ----

    @GetMapping("/{id}/days")
    public List<CalendarDay> days(@PathVariable Long id, @RequestParam(required = false) Integer year) {
        find(id);
        if (year != null) {
            return dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id,
                    LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31));
        }
        return dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id, LocalDate.MIN, LocalDate.MAX);
    }

    /** Remplace tous les jours de l'année donnée (édition annuelle depuis l'UI). */
    @PutMapping("/{id}/days")
    @Transactional
    public List<CalendarDay> replaceYear(@PathVariable Long id, @RequestParam Integer year,
                                         @Valid @RequestBody List<CalendarDayRequest> days) {
        find(id);
        if (year < 1970 || year > 2999) {
            throw new IllegalArgumentException("Année invalide : " + year);
        }
        LocalDate start = LocalDate.of(year, 1, 1);
        LocalDate end = LocalDate.of(year, 12, 31);
        List<CalendarDay> existing = dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id, start, end);
        dayRepository.deleteAll(existing);

        Calendar calendar = find(id);
        List<CalendarDay> newDays = days.stream().map(dreq -> {
            CalendarDay day = new CalendarDay();
            day.setCalendar(calendar);
            day.setDayDate(dreq.dayDate());
            day.setStatus(dreq.status());
            day.setLabel(dreq.label());
            return day;
        }).toList();
        return dayRepository.saveAll(newDays);
    }

    private Calendar find(Long id) {
        return calendarRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Calendrier introuvable : " + id));
    }
}
