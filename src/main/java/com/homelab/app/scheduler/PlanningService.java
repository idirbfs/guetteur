package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Planning prévisionnel : pour chaque chaîne et chaque jour de l'horizon, la
 * cellule indique si un déclencheur partira ce jour, si le calendrier ferme le
 * jour, et la date de production correspondante (ainsi que la production existante).
 */
@Service
public class PlanningService {

    private final JobTriggerRepository triggerRepository;
    private final ChainRepository chainRepository;
    private final ProductionRepository productionRepository;
    private final CalendarService calendarService;
    private final ProductionDateResolver dateResolver;
    private final SchedulerProperties properties;

    public PlanningService(JobTriggerRepository triggerRepository, ChainRepository chainRepository,
                           ProductionRepository productionRepository, CalendarService calendarService,
                           ProductionDateResolver dateResolver, SchedulerProperties properties) {
        this.triggerRepository = triggerRepository;
        this.chainRepository = chainRepository;
        this.productionRepository = productionRepository;
        this.calendarService = calendarService;
        this.dateResolver = dateResolver;
        this.properties = properties;
    }

    // ---- DTO ----
    public record DayCell(String date, boolean planned, boolean closed, String label,
                          String productionDate, Long productionId, String productionStatus) {}
    /** {@code environmentCode} (portée {@code ENV:<code>}) sert au filtre par droits. */
    public record ChainPlan(Long chainId, String chainName, String applicationCode, List<DayCell> days,
                            String environmentCode) {}

    public List<ChainPlan> plan(int days) {
        int horizon = Math.max(1, Math.min(days, 31));
        ZoneId zone = ZoneId.of(properties.getTimezone());
        LocalDate today = LocalDate.now(zone);
        Map<Long, List<JobTrigger>> byChain = new LinkedHashMap<>();
        for (JobTrigger t : triggerRepository.findByEnabledTrue()) {
            if (t.getTargetType() == com.homelab.app.domain.TargetType.CHAIN && t.getScheduleType() != ScheduleType.MANUAL
                    && t.getScheduleType() != ScheduleType.WEBHOOK) {
                byChain.computeIfAbsent(t.getTargetId(), k -> new ArrayList<>()).add(t);
            }
        }
        List<ChainPlan> result = new ArrayList<>();
        // productions existantes indexées par (chainId -> dateProduction)
        List<Production> recent = productionRepository.findAll().stream()
                .filter(p -> !p.getDateProduction().isBefore(today.minusDays(2))
                        && !p.getDateProduction().isAfter(today.plusDays(horizon)))
                .toList();

        for (Chain chain : chainRepository.findAll()) {
            List<JobTrigger> triggers = byChain.getOrDefault(chain.getId(), List.of());
            List<DayCell> cells = new ArrayList<>();
            for (int i = 0; i < horizon; i++) {
                LocalDate day = today.plusDays(i);
                LocalDateTime dayStart = day.atStartOfDay();
                LocalDateTime dayEnd = day.plusDays(1).atStartOfDay();
                boolean planned = false;
                boolean closed = false;
                String label = null;
                LocalDate bestProd = null;

                for (JobTrigger trigger : triggers) {
                    try {
                        boolean calOpen = trigger.getCalendar() == null
                                || calendarService.isOpen(trigger.getCalendar(), day);
                        if (trigger.getScheduleType() == ScheduleType.CRON) {
                            CronExpression cron = CronExpression.parse(trigger.getCronExpression());
                            ZonedDateTime cursor = ZonedDateTime.of(dayStart.minusHours(24), zone);
                            ZonedDateTime limit = ZonedDateTime.of(dayEnd, zone);
                            final JobTrigger cronTrigger = trigger;
                            int guard = 0;
                            while (guard++ < 20) {
                                ZonedDateTime next = cron.next(cursor);
                                if (next == null || next.isAfter(limit)) break;
                                if (!next.toLocalDateTime().isBefore(dayEnd)) break;
                                if (!next.toLocalDateTime().isBefore(dayStart)) {
                                    planned = planned || calOpen;
                                    if (!calOpen) {
                                        closed = true;
                                        label = cronTrigger.getCalendar() != null ? cronTrigger.getCalendar().getName() : null;
                                    } else {
                                        LocalDate prod = resolveProd(next.toInstant(), cronTrigger, zone);
                                        if (bestProd == null || bestProd.isBefore(prod)) bestProd = prod;
                                    }
                                }
                                cursor = next;
                            }
                        } else if (trigger.getScheduleType() == ScheduleType.CYCLIC) {
                            // cyclique : de la fenêtre du jour
                            if (calOpen) {
                                planned = true;
                                final JobTrigger cyclicTrigger = trigger;
                                LocalDate prod = resolveProd(ZonedDateTime.of(dayStart, zone).toInstant(), cyclicTrigger, zone);
                                if (bestProd == null || bestProd.isBefore(prod)) bestProd = prod;
                            } else {
                                closed = true;
                                label = trigger.getCalendar() != null ? trigger.getCalendar().getName() : null;
                            }
                        }
                    } catch (IllegalArgumentException ignored) {
                        // cron ou fenêtre invalide : cellule simplement non planifiée
                    }
                }

                Long productionId = null;
                String productionStatus = null;
                final LocalDate expectedProd = bestProd;
                Optional<Production> existing = recent.stream()
                        .filter(p -> p.getChain().getId().equals(chain.getId())
                                && (expectedProd != null ? expectedProd.equals(p.getDateProduction()) : day.equals(p.getDateProduction())))
                        .findFirst();
                if (existing.isPresent()) {
                    productionId = existing.get().getId();
                    productionStatus = existing.get().getStatus() != null ? existing.get().getStatus().name() : null;
                }

                cells.add(new DayCell(day.toString(), planned, closed, label,
                        bestProd != null ? bestProd.toString() : null, productionId, productionStatus));
            }
            result.add(new ChainPlan(chain.getId(), chain.getName(), chain.getApplication().getCode(), cells,
                    chain.getEnvironmentCode()));
        }
        return result;
    }

    /** Date de production prévisionnelle pour un tirage à l'instant 'slot'. */
    private LocalDate resolveProd(Instant slot, JobTrigger trigger, ZoneId zone) {
        LocalDate fireDate = LocalDateTime.ofInstant(slot, zone).toLocalDate();
        try {
            return dateResolver.resolve(fireDate, trigger);
        } catch (IllegalStateException e) {
            return fireDate;
        }
    }
}
