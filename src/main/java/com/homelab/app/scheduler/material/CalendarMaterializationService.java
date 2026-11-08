package com.homelab.app.scheduler.material;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarDay;
import com.homelab.app.domain.CalendarDayStatus;
import com.homelab.app.domain.CalendarOpening;
import com.homelab.app.repository.CalendarDayRepository;
import com.homelab.app.repository.CalendarOpeningRepository;
import com.homelab.app.scheduler.ClockService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Jalon 2 — matérialisation des calendriers (cadrage D2) :
 * la table calendar_opening contient TOUTES les dates de [N-365, N+365], OPEN ou CLOSED,
 * pour chaque calendrier. Le `isOpen` du moteur devient une simple lecture.
 *
 * Cali-points de (re)génération :
 *   - boot de l'application (tous les calendriers),
 *   - édition des jours d'un calendrier (l'API appelle materializeAsyncCalendar),
 *   - la fenêtre glisse d'elle-même via les boot/édition ; vérif annuelle (1er novembre) la suit.
 */
@Service
public class CalendarMaterializationService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(CalendarMaterializationService.class);

    static final int PASSE = 365;
    static final int FUTUR = 365;

    private final CalendarDayRepository calendarDayRepository;
    private final CalendarOpeningRepository openingRepository;
    private final com.homelab.app.repository.CalendarRepository calendarRepository;
    private final ClockService clock;

    public CalendarMaterializationService(CalendarDayRepository calendarDayRepository,
                                          CalendarOpeningRepository openingRepository,
                                          com.homelab.app.repository.CalendarRepository calendarRepository,
                                          ClockService clock) {
        this.calendarDayRepository = calendarDayRepository;
        this.openingRepository = openingRepository;
        this.calendarRepository = calendarRepository;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            materializeAll();
        } catch (Exception e) {
            log.warn("Matérialisation des calendriers différée (première montée) : {}", e.getMessage());
        }
    }

    @Transactional
    public void materializeAll() {
        for (Calendar calendar : calendarRepository.findAll()) {
            materialize(calendar);
        }
    }

    /** (Re)génération du calendrier [N-365, N+366] avec régularisation du calendrier avec/jeu/edges. */
    @Transactional
    public void materialize(Calendar calendar) {
        LocalDate today = clock.today();
        LocalDate debut = today.minusDays(PASSE);
        LocalDate fin = today.plusDays(FUTUR);

        // jours renseignés par l'utilisateur pour cet encyclopédie (verrouillé OPEN/CLOSED)
        Map<LocalDate, CalendarDay> rows = new HashMap<>();
        for (CalendarDay day : calendarDayRepository
                .findByCalendarIdAndDayDateBetweenOrderByDayDateAsc(calendar.getId(), debut, fin)) {
            rows.put(day.getDayDate(), day);
        }

        // composée-exclusive : l'état du calendrier de base sert de base de départ
        Calendar base = calendar.getBaseCalendar();
        Map<LocalDate, CalendarDayStatus> baseEtat = new HashMap<>();
        if (base != null) {
            List<CalendarOpening> baseRows =
                    openingRepository.findByCalendarIdAndJourBetween(base.getId(), debut, fin);
            if (baseRows.isEmpty()) {
                materialize(base); // fige la implémentation à la racine
            }
            for (CalendarOpening o : openingRepository
                    .findByCalendarIdAndJourBetween(base.getId(), debut, fin)) {
                baseEtat.put(o.getJour(), o.getJourEtat());
            }
        }

        List<CalendarOpening> remplacé = new ArrayList<>();
        LocalDate day = debut;
        while (!day.isAfter(fin)) {
            // état EFFECTIVEMENT lu : ligne explicite sinon héritage de base sinon OPEN (défaut vraie idempotence)
            CalendarDayStatus etat = rows.containsKey(day)
                    ? rows.get(day).getStatus()
                    : baseEtat.getOrDefault(day, CalendarDayStatus.OPEN);
            String label = rows.containsKey(day) ? rows.get(day).getLabel() : null;
            remplacé.add(buildOpening(calendar.getId(), day, etat, label));
            day = day.plusDays(1);
        }

        // sauvegarde sans supprimer les lignes déjà connues (le batch SQL, insert/update)
        List<CalendarOpening> existantes = openingRepository
                .findByCalendarIdAndJourBetween(calendar.getId(), debut, fin);
        Map<LocalDate, CalendarOpening> parJour = new HashMap<>();
        for (CalendarOpening o : existantes) {
            parJour.put(o.getJour(), o);
        }
        Instant now = clock.now();
        for (CalendarOpening o : remplacé) {
            CalendarOpening existing = parJour.get(o.getJour());
            if (existing == null) {
                o.setUpdatedAt(now);
                openingRepository.save(o);
            } else if (existing.getJourEtat() != o.getJourEtat() || existing.getLabel() != null) {
                existing.setJourEtat(o.getJourEtat());
                existing.setLabel(o.getLabel() != null ? o.getLabel() : existing.getLabel());
                existing.setUpdatedAt(now);
                openingRepository.save(existing);
            }
        }
        log.debug("Calendrier {} matérialisé", calendar.getId());
    }

    private CalendarOpening buildOpening(Long calendarId, LocalDate jour, CalendarDayStatus etat, String label) {
        CalendarOpening o = new CalendarOpening();
        o.setCalendarId(calendarId);
        o.setJour(jour);
        o.setJourEtat(etat);
        o.setLabel(label);
        return o;
    }
}
