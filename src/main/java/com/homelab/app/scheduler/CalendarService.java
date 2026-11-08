package com.homelab.app.scheduler;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarDayStatus;
import com.homelab.app.domain.CalendarOpening;
import com.homelab.app.repository.CalendarDayRepository;
import com.homelab.app.repository.CalendarOpeningRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Jalon 2 : le moteur LIT la table matérialisée `calendar_opening` (cadrage D2).
 * Si une date de la table est absente (hors fenêtre de la matérialisation : à
 * venir lis hors fenêtre, ou calendrier jamais matérialisé), fallback sur la
 * lecture de calendar_day : jour renseigné OPEN/CLOSED, non renseigné = ouvert.
 */
@Service
public class CalendarService {

    private final CalendarOpeningRepository openingRepository;
    private final CalendarDayRepository dayRepository;

    public CalendarService(CalendarOpeningRepository openingRepository,
                           CalendarDayRepository dayRepository) {
        this.openingRepository = openingRepository;
        this.dayRepository = dayRepository;
    }

    public boolean isOpen(Calendar calendar, LocalDate jour) {
        Optional<CalendarOpening> row =
                openingRepository.findByCalendarIdAndJour(calendar.getId(), jour);
        if (row.isPresent()) {
            return row.get().getJourEtat() == CalendarDayStatus.OPEN;
        }
        // hors fenêtre de matérialisation : lecture brute de transition
        return dayRepository.findByCalendarIdAndDayDate(calendar.getId(), jour)
                .map(d -> d.getStatus() == CalendarDayStatus.OPEN)
                .orElse(true); // convention : jour non renseigné = ouvert
    }

    /** Dernier jour ouvert ≤ base (marche arrière maximum de 400 jours). */
    public LocalDate previousOpenDay(Calendar calendar, LocalDate base) {
        LocalDate day = base;
        for (int i = 0; i < 400; i++) {
            if (isOpen(calendar, day)) {
                return day;
            }
            day = day.minusDays(1);
        }
        throw new IllegalStateException(
                "Aucun jour ouvert trouvé en 400 jours pour le calendrier " + calendar.getName());
    }
}
