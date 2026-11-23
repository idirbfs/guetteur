package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.execution.lecture.LecteurExecutions;
import com.homelab.app.execution.lecture.ProductionVue;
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
import java.util.Set;
import com.homelab.app.domain.Calendar;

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
    private final LecteurExecutions lecteur;

    public PlanningService(JobTriggerRepository triggerRepository, ChainRepository chainRepository,
                           ProductionRepository productionRepository, CalendarService calendarService,
                           ProductionDateResolver dateResolver, SchedulerProperties properties, LecteurExecutions lecteur) {
        this.lecteur = lecteur;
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
    public record ChainPlan(Long chainId, String chainName, List<DayCell> days,
                            String environmentCode) {}

    /**
     * Hypothèse de simulation « et si » : jours supposés fermés ({@code fermes}) ou ouverts ({@code ouverts}) dans les
     * calendriers concernés ({@code calendriers} vide = tous). Rien n'est écrit : seule la lecture des calendriers est
     * surchargée. Un jour à la fois fermé et ouvert est fermé (le plus prudent).
     */
    public record Hypothese(Set<LocalDate> fermes, Set<LocalDate> ouverts, Set<Long> calendriers) {
        public static final Hypothese AUCUNE = new Hypothese(Set.of(), Set.of(), Set.of());

        boolean concerne(Calendar calendrier) {
            return calendriers.isEmpty() || calendriers.contains(calendrier.getId());
        }
    }

    public enum TypeDifference { SUPPRIMEE, AJOUTEE, DECALEE }

    /** Différence d'une cellule jour/chaîne entre le planning réel et le planning simulé. */
    public record Difference(Long chainId, String chainName, String environmentCode,
                             String date, TypeDifference type, boolean plannedAvant, boolean plannedApres,
                             String productionDateAvant, String productionDateApres) {}

    public record Simulation(List<ChainPlan> planning, List<Difference> differences) {}

    /** Planning recalculé sous l'hypothèse, avec le différentiel par rapport au planning réel. */
    public Simulation simuler(int days, Hypothese hypothese) {
        List<ChainPlan> reel = plan(days, Hypothese.AUCUNE);
        List<ChainPlan> simule = plan(days, hypothese);
        List<Difference> differences = new ArrayList<>();
        for (int c = 0; c < reel.size(); c++) {
            ChainPlan avant = reel.get(c);
            ChainPlan apres = simule.get(c);
            for (int j = 0; j < avant.days().size(); j++) {
                DayCell a = avant.days().get(j);
                DayCell b = apres.days().get(j);
                TypeDifference type = null;
                if (a.planned() && !b.planned()) {
                    type = TypeDifference.SUPPRIMEE;
                } else if (!a.planned() && b.planned()) {
                    type = TypeDifference.AJOUTEE;
                } else if (a.planned() && b.planned() && !java.util.Objects.equals(a.productionDate(), b.productionDate())) {
                    type = TypeDifference.DECALEE;
                }
                if (type != null) {
                    differences.add(new Difference(avant.chainId(), avant.chainName(),
                            avant.environmentCode(), a.date(), type, a.planned(), b.planned(),
                            a.productionDate(), b.productionDate()));
                }
            }
        }
        return new Simulation(simule, differences);
    }

    public List<ChainPlan> plan(int days) {
        return plan(days, Hypothese.AUCUNE);
    }

    private boolean ouvert(Calendar calendrier, LocalDate jour, Hypothese h) {
        if (h.concerne(calendrier)) {
            if (h.fermes().contains(jour)) {
                return false;
            }
            if (h.ouverts().contains(jour)) {
                return true;
            }
        }
        return calendarService.isOpen(calendrier, jour);
    }

    public List<ChainPlan> plan(int days, Hypothese hypothese) {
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
        // dernière occurrence seulement : un cyclique produit des centaines de productions par jour et par chaîne
        List<Production> recent = productionRepository.dernieresOccurrences(today.minusDays(2), today.plusDays(horizon));
        List<Chain> chaines = chainRepository.findAll();
        if (lecteur.actif()) {
            recent = avecLeMagasin(recent, chaines, today.minusDays(2), today.plusDays(horizon));
        }

        for (Chain chain : chaines) {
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
                                || ouvert(trigger.getCalendar(), day, hypothese);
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
                                        LocalDate prod = resolveProd(next.toInstant(), cronTrigger, zone, hypothese);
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
                                LocalDate prod = resolveProd(ZonedDateTime.of(dayStart, zone).toInstant(), cyclicTrigger, zone, hypothese);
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
            result.add(new ChainPlan(chain.getId(), chain.getName(), cells,
                    chain.getEnvironmentCode()));
        }
        return result;
    }

    /**
     * Mode redis : dernière occurrence de chaque (chaîne, date) parmi l'archive (écartée si la production est dans le magasin,
     * qui l'emporte) et les productions du magasin. Seuls id, chaîne, date, occurrence et statut servent au planning.
     */
    private List<Production> avecLeMagasin(List<Production> archive, List<Chain> chaines, LocalDate debut, LocalDate fin) {
        Map<Long, Chain> parId = new java.util.HashMap<>();
        chaines.forEach(c -> parId.put(c.getId(), c));
        Map<String, Production> derniere = new LinkedHashMap<>();
        List<ProductionVue> magasin = lecteur.productions(Set.of());
        Set<Long> masquees = new java.util.HashSet<>();
        magasin.forEach(p -> masquees.add(p.id()));
        for (Production p : archive) {
            if (!masquees.contains(p.getId())) {
                retenir(derniere, p);
            }
        }
        for (ProductionVue v : magasin) {
            Chain c = parId.get(v.chaineId());
            if (c == null || v.date().isBefore(debut) || v.date().isAfter(fin)) {
                continue;
            }
            Production p = new Production();
            p.setId(v.id());
            p.setChain(c);
            p.setDateProduction(v.date());
            p.setOccurrence(v.occurrence());
            p.setStatus(v.statut());
            retenir(derniere, p);
        }
        return new ArrayList<>(derniere.values());
    }

    private static void retenir(Map<String, Production> derniere, Production p) {
        derniere.merge(p.getChain().getId() + "|" + p.getDateProduction(), p,
                (a, b) -> b.getOccurrence() > a.getOccurrence() ? b : a);
    }

    /** Date de production prévisionnelle pour un tirage à l'instant 'slot'. */
    private LocalDate resolveProd(Instant slot, JobTrigger trigger, ZoneId zone, Hypothese hypothese) {
        LocalDate fireDate = LocalDateTime.ofInstant(slot, zone).toLocalDate();
        try {
            if (hypothese == Hypothese.AUCUNE || trigger.getCalendar() == null) {
                return dateResolver.resolve(fireDate, trigger);
            }
            // même règle que ProductionDateResolver (offset puis dernier jour ouvert), avec les jours simulés
            int offset = trigger.getProductionDateOffset() != null ? trigger.getProductionDateOffset() : 0;
            LocalDate jour = fireDate.plusDays(offset);
            for (int i = 0; i < 400; i++) {
                if (ouvert(trigger.getCalendar(), jour, hypothese)) {
                    return jour;
                }
                jour = jour.minusDays(1);
            }
            return fireDate;
        } catch (IllegalStateException e) {
            return fireDate;
        }
    }
}
