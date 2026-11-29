package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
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

@Tag(name = "Calendriers", description = "Calendriers : d'un environnement, partagés entre environnements, ou globaux")
@RestController
@RequestMapping("/api/v1/calendars")
public class CalendarController {

    /**
     * {@code environmentId} : environnement propriétaire, facultatif depuis #281 (absent = calendrier global ou partagé ; il ne
     * change jamais après la création, et à la modification il est ignoré pour un calendrier sans propriétaire).
     * {@code partageAvec} : environnements autorisés en plus du propriétaire (absent = inchangé, liste vide = aucun).
     */
    public record CalendarRequest(Long environmentId, @NotBlank String name, CalendarKind kind,
                                  Long baseCalendarId, String description, List<Long> partageAvec) {
        public CalendarRequest(Long environmentId, String name, CalendarKind kind, Long baseCalendarId, String description) {
            this(environmentId, name, kind, baseCalendarId, description, null);
        }
    }

    /** Calendrier tel que l'interface le lit (mêmes champs qu'avant #281, plus {@code global} et {@code partageAvec}). */
    public record CalendarView(Long id, Long environmentId, String environmentCode, String name, CalendarKind kind,
                               CalendarView baseCalendar, String description, boolean global,
                               List<EnvironnementPartage> partageAvec, com.homelab.app.scheduler.UtilisationsService.Resume utilisePar) {
        static CalendarView de(Calendar c, com.homelab.app.scheduler.UtilisationsService.Resume utilisePar) {
            return de(c, true, utilisePar);
        }

        private static CalendarView de(Calendar c, boolean avecBase, com.homelab.app.scheduler.UtilisationsService.Resume utilisePar) {
            return new CalendarView(c.getId(), c.getEnvironmentId(), c.getEnvironmentCode(), c.getName(), c.getKind(),
                    avecBase && c.getBaseCalendar() != null ? de(c.getBaseCalendar(), false, null) : null, c.getDescription(),
                    c.global(), EnvironnementPartage.de(c.getPartages()), utilisePar);
        }
    }

    public record CalendarDayRequest(@NotNull LocalDate dayDate, @NotNull CalendarDayStatus status, String label) {
    }

    private final CalendarRepository calendarRepository;
    private final CalendarDayRepository dayRepository;
    private final EnvironmentRepository environmentRepository;
    private final AppAuth auth;
    private final com.homelab.app.scheduler.material.CalendarMaterializationService materializer;
    private final com.homelab.app.scheduler.UtilisationsService utilisations;

    public CalendarController(CalendarRepository calendarRepository, CalendarDayRepository dayRepository,
                              EnvironmentRepository environmentRepository, AppAuth auth,
                              com.homelab.app.scheduler.material.CalendarMaterializationService materializer,
                              com.homelab.app.scheduler.UtilisationsService utilisations) {
        this.utilisations = utilisations;
        this.calendarRepository = calendarRepository;
        this.dayRepository = dayRepository;
        this.environmentRepository = environmentRepository;
        this.auth = auth;
        this.materializer = materializer;
    }

    // ---- Calendriers ----

    /** Sans paramètre : tous les calendriers lisibles ; {@code environmentId} : ceux que l'environnement peut utiliser. */
    @GetMapping
    @Transactional(readOnly = true)
    public List<CalendarView> list(@RequestParam(required = false) Long environmentId) {
        AppAuth.LectureObjets lisibles = auth.lectureObjets(TypeDroit.CALENDRIER);
        var resumes = utilisations.resumes(com.homelab.app.scheduler.UtilisationsService.Type.CALENDRIER, applicationsLisibles());
        return (environmentId != null ? calendarRepository.utilisablesPar(environmentId) : calendarRepository.findAllByOrderByName())
                .stream().filter(c -> lisibles.permet(c.getEnvironment(), c.getPartages()))
                .map(c -> CalendarView.de(c, resumes.getOrDefault(c.getId(), com.homelab.app.scheduler.UtilisationsService.Resume.VIDE)))
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public CalendarView get(@PathVariable Long id) {
        Calendar calendar = find(id);
        if (!auth.lectureObjets(TypeDroit.CALENDRIER).permet(calendar.getEnvironment(), calendar.getPartages())) {
            throw new org.springframework.security.access.AccessDeniedException("Droit manquant : lecture du calendrier " + id);
        }
        return CalendarView.de(calendar, utilisations.resume(com.homelab.app.scheduler.UtilisationsService.Type.CALENDRIER, id, applicationsLisibles()));
    }

    /** Qui utilise ce calendrier (déclencheurs, échéances, calendriers dérivés) : environnements, applications, jobs (#282). */
    @GetMapping("/{id}/utilisations")
    @Transactional(readOnly = true)
    public List<com.homelab.app.scheduler.UtilisationsService.ArbreEnv> utilisations(@PathVariable Long id) {
        cal(find(id), ActionDroit.READ);
        return utilisations.arbre(com.homelab.app.scheduler.UtilisationsService.Type.CALENDRIER, id, applicationsLisibles());
    }

    /** Applications dont l'appelant peut lire la chaîne : les seuls liens comptés et détaillés. */
    private java.util.function.BiPredicate<Long, String> applicationsLisibles() {
        AppAuth.Acces chaines = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        return (chaine, code) -> chaines.permet(chaine, code);
    }

    @PostMapping
    @Transactional
    public CalendarView create(@Valid @RequestBody CalendarRequest req) {
        Environment environnement = req.environmentId() == null ? null : environmentRepository.findById(req.environmentId())
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + req.environmentId()));
        auth.assertEcritureObjet(TypeDroit.CALENDRIER, environnement);
        if (calendarRepository.existsByName(req.name())) {
            throw new ConflictException("Calendrier déjà défini : " + req.name());
        }
        Calendar calendar = new Calendar();
        calendar.setEnvironment(environnement);
        calendar.setName(req.name());
        calendar.setKind(req.kind() != null ? req.kind() : CalendarKind.STANDARD);
        applyBase(calendar, req);
        appliquerPartage(calendar, req);
        calendar.setDescription(req.description());
        return CalendarView.de(calendarRepository.save(calendar), com.homelab.app.scheduler.UtilisationsService.Resume.VIDE);
    }

    @PutMapping("/{id}")
    @Transactional
    public CalendarView update(@PathVariable Long id, @Valid @RequestBody CalendarRequest req) {
        Calendar calendar = find(id);
        auth.assertEcritureObjet(TypeDroit.CALENDRIER, calendar.getEnvironment());
        if (calendar.getEnvironment() != null && req.environmentId() != null
                && !calendar.getEnvironment().getId().equals(req.environmentId())) {
            throw new RequeteInvalide("L'environnement propriétaire d'un calendrier ne peut pas être modifié");
        }
        if (!calendar.getName().equals(req.name()) && calendarRepository.existsByName(req.name())) {
            throw new ConflictException("Calendrier déjà défini : " + req.name());
        }
        calendar.setName(req.name());
        if (req.kind() != null) {
            calendar.setKind(req.kind());
        }
        applyBase(calendar, req);
        appliquerPartage(calendar, req);
        calendar.setDescription(req.description());
        Calendar saved = calendarRepository.save(calendar);
        return CalendarView.de(saved, utilisations.resume(com.homelab.app.scheduler.UtilisationsService.Type.CALENDRIER, saved.getId(), applicationsLisibles()));
    }

    private void appliquerPartage(Calendar calendar, CalendarRequest req) {
        if (req.partageAvec() != null) {
            calendar.getPartages().clear();
            calendar.getPartages().addAll(EnvironnementPartage.resoudre(environmentRepository, req.partageAvec()));
        }
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id) {
        cal(find(id), ActionDroit.WRITE);
        dayRepository.deleteAll(dayRepository.findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(id, LocalDate.MIN, LocalDate.MAX));
        calendarRepository.deleteById(id);
    }

    /** Droit sur un calendrier (#281) : lecture selon propriétaire, partage et globalité ; écriture selon le propriétaire. */
    private void cal(Calendar calendar, ActionDroit action) {
        if (action == ActionDroit.WRITE) {
            auth.assertEcritureObjet(TypeDroit.CALENDRIER, calendar.getEnvironment());
        } else if (!auth.lectureObjets(TypeDroit.CALENDRIER).permet(calendar.getEnvironment(), calendar.getPartages())) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "Droit manquant : lecture du calendrier " + calendar.getId());
        }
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
    @Transactional(readOnly = true)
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
            throw new RequeteInvalide("Année invalide : " + year);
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
