package com.homelab.app.scheduler;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarDay;
import com.homelab.app.domain.CalendarDayStatus;
import com.homelab.app.repository.CalendarDayRepository;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Optional;

/**
 * Éligibilité des journées d'exploitation.
 * <p>
 * Conventions (décidées pour le jalon 2, à préciser dans l'UI jalon 3) :
 * <ul>
 *   <li>journée renseignée : son statut fait foi (OPEN / CLOSED) ;</li>
 *   <li>journée non renseignée : ouverte par défaut ;</li>
 *   <li>EXCLUSIVE / COMPOSED : héritent du calendrier de base ; les jours
 *       marqués CLOSED sur le calendrier lui-même ferment (approximation VTOM,
 *       raffinée quand l'UI d'édition existera).</li>
 * </ul>
 */
@Service
public class CalendarService {

    private final CalendarDayRepository dayRepository;

    public CalendarService(CalendarDayRepository dayRepository) {
        this.dayRepository = dayRepository;
    }

    public boolean isOpen(Calendar calendar, LocalDate day) {
        Optional<CalendarDay> row = dayRepository.findByCalendarIdAndDayDate(calendar.getId(), day);
        if (row.isPresent()) {
            return row.get().getStatus() == CalendarDayStatus.OPEN;
        }
        if (calendar.getBaseCalendar() != null) {
            return isOpen(calendar.getBaseCalendar(), day);
        }
        return true;
    }

    /** Dernier jour ouvert <= base (en remontant d'au plus 400 jours). */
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
