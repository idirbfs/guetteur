package com.homelab.app.web;

import java.util.Set;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping({"/api/v1/calendars", "/api/calendars"})
public class CalendarController {

    public record CalendarRequest(@NotNull Long applicationId, @NotBlank String name, CalendarKind kind,
                                  Long baseCalendarId, String description) {
    }

    public record CalendarDayRequest(@NotNull LocalDate dayDate, @NotNull CalendarDayStatus status, String label) {
    }

    private final CalendarRepository calendarRepository;
    private final CalendarDayRepository dayRepository;
    private final ApplicationRepository applicationRepository;
    private final com.homelab.app.scheduler.EnvironnementAncien environnementAncien;
    private final AppAuth auth;
    private final com.homelab.app.scheduler.material.CalendarMaterializationService materializer;

    public CalendarController(CalendarRepository calendarRepository, CalendarDayRepository dayRepository,
                              ApplicationRepository applicationRepository, AppAuth auth,
                              com.homelab.app.scheduler.material.CalendarMaterializationService materializer,
                              com.homelab.app.scheduler.EnvironnementAncien environnementAncien) {
        this.environnementAncien = environnementAncien;
        this.calendarRepository = calendarRepository;
        this.dayRepository = dayRepository;
        this.applicationRepository = applicationRepository;
        this.auth = auth;
        this.materializer = materializer;
    }

    // ---- Calendriers ----

    @GetMapping
    public List<Calendar> list(@RequestParam(required = false) Long applicationId,
                               @RequestParam(required = false) Long environmentId) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CALENDRIER, ActionDroit.READ);
        var stream = applicationId != null
                ? calendarRepository.findByApplicationIdOrderByName(applicationId).stream()
                : environmentId != null
                ? calendarRepository.findByEnvironment_IdOrderByName(environmentId).stream()
                : calendarRepository.findAll().stream();
        if (applicationId != null && environmentId != null) {
            stream = stream.filter(c -> c.getEnvironment() != null && environmentId.equals(c.getEnvironment().getId()));
        }
        return stream.filter(c -> lisibles.permet(envDe(c)))
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    public Calendar get(@PathVariable Long id) {
        Calendar calendar = find(id);
        auth.assertDroit(envDe(calendar), TypeDroit.CALENDRIER, ActionDroit.READ);
        return calendar;
    }

    @PostMapping
    public Calendar create(@Valid @RequestBody CalendarRequest req) {
        Application app = applicationRepository.findById(req.applicationId())
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + req.applicationId()));
        auth.assertDroit(environnementAncien.get(), TypeDroit.CALENDRIER, ActionDroit.WRITE);
        Calendar calendar = new Calendar();
        calendar.setApplication(app);
        calendar.setEnvironment(environnementAncien.get());
        calendar.setName(req.name());
        calendar.setKind(req.kind() != null ? req.kind() : CalendarKind.STANDARD);
        applyBase(calendar, req);
        calendar.setDescription(req.description());
        return calendarRepository.save(calendar);
    }

    @PutMapping("/{id}")
    public Calendar update(@PathVariable Long id, @Valid @RequestBody CalendarRequest req) {
        Calendar calendar = find(id);
        auth.assertDroit(envDe(calendar), TypeDroit.CALENDRIER, ActionDroit.WRITE);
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
        cal(find(id), ActionDroit.WRITE);
        dayRepository.deleteAll(dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id, LocalDate.MIN, LocalDate.MAX));
        calendarRepository.deleteById(id);
    }

    /** Environnement du calendrier ; un calendrier sans environnement relève de {@code _OLD_}. */
    private com.homelab.app.domain.Environment envDe(Calendar c) {
        return c.getEnvironment() != null ? c.getEnvironment() : environnementAncien.get();
    }

    /** Droit sur un calendrier : son environnement. */
    private void cal(Calendar calendar, ActionDroit action) {
        auth.assertDroit(envDe(calendar), TypeDroit.CALENDRIER, action);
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
        cal(find(id), ActionDroit.READ);
        if (year != null) {
            return dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id,
                    LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31));
        }
        return dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id, LocalDate.MIN, LocalDate.MAX);
    }

    /** Remplace tous les jours de l'année donnée (édition annuelle depuis l'UI) + rematérialisation. */
    @PutMapping("/{id}/days")
    @Transactional
    public List<CalendarDay> replaceYear(@PathVariable Long id, @RequestParam Integer year,
                                         @Valid @RequestBody List<CalendarDayRequest> days) {
        cal(find(id), ActionDroit.WRITE);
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
        List<CalendarDay> saved = dayRepository.saveAll(newDays);
        try {
            materializer.materialize(calendar);
        } catch (Exception e) {
            // matérialisation : le board de planning tombera sur le fallback déjà présent
            org.slf4j.LoggerFactory.getLogger(CalendarController.class)
                    .warn("Rematérialisation du calendrier {} impossible en mode dégradé", id, e);
        }
        return saved;
    }


    private Calendar find(Long id) {
        return calendarRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Calendrier introuvable : " + id));
    }
}
