package com.homelab.app.scheduler;

import com.homelab.app.domain.*;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Transforme les déclencheurs en productions :
 * évaluation des créneaux (CRON / CYCLIC) depuis le dernier tick,
 * filtrage par calendrier, rattrapage selon la politique du trigger.
 */
@Service
public class TriggerScheduler {

    private static final Logger log = LoggerFactory.getLogger(TriggerScheduler.class);

    private final JobTriggerRepository triggerRepository;
    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final ChainStepRepository stepRepository;
    private final ChainRepository chainRepository;
    private final CalendarService calendarService;
    private final ProductionDateResolver dateResolver;
    private final SchedulerProperties properties;
    private final PublicateurTempsReel temps;
    private final ChainLinkRepository linkRepository;
    private final com.homelab.app.repository.SautEtapePrevuRepository sautsPrevus;
    /** Une transaction indépendante par déclencheur : l'échec de l'un n'annule pas les autres. */
    private final TransactionTemplate perTriggerTx;

    public TriggerScheduler(JobTriggerRepository triggerRepository, ProductionRepository productionRepository,
                            RunRepository runRepository, ChainStepRepository stepRepository,
                            ChainRepository chainRepository,
                            CalendarService calendarService, ProductionDateResolver dateResolver,
                            SchedulerProperties properties, PlatformTransactionManager txManager,
                            PublicateurTempsReel temps, ChainLinkRepository linkRepository,
                            com.homelab.app.repository.SautEtapePrevuRepository sautsPrevus) {
        this.sautsPrevus = sautsPrevus;
        this.linkRepository = linkRepository;
        this.triggerRepository = triggerRepository;
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.stepRepository = stepRepository;
        this.chainRepository = chainRepository;
        this.calendarService = calendarService;
        this.dateResolver = dateResolver;
        this.properties = properties;
        this.temps = temps;
        this.perTriggerTx = new TransactionTemplate(txManager);
        this.perTriggerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Appelé à chaque tick. Chaque déclencheur est traité dans sa propre transaction : une violation
     * de contrainte (chaîne supprimée, collision avec un lancement manuel…) marquerait sinon toute la
     * transaction du tick en rollback-only et ferait perdre les productions de tous les autres.
     */
    public void computeProductions(Instant now) {
        ZoneId zone = ZoneId.of(properties.getTimezone());
        for (Long triggerId : triggerRepository.findByEnabledTrue().stream().map(JobTrigger::getId).toList()) {
            try {
                perTriggerTx.executeWithoutResult(status ->
                        triggerRepository.findById(triggerId)
                                .filter(t -> Boolean.TRUE.equals(t.getEnabled()))
                                .ifPresent(t -> processTrigger(t, now, zone)));
            } catch (Exception e) {
                log.error("Erreur sur le déclencheur {}, les autres déclencheurs ne sont pas affectés", triggerId, e);
            }
        }
    }

    /** Lancement manuel : contourne calendar et créneaux. */
    @Transactional
    public Production fireNow(JobTrigger trigger, Instant now) {
        LocalDate fireDate = LocalDateTime.ofInstant(now, ZoneId.of(properties.getTimezone())).toLocalDate();
        return createProductionIfAbsent(trigger, fireDate, now);
    }

    /**
     * Création d'une production par un appel de webhook : mêmes runs et mêmes productions liées que le tick ou
     * {@link #fireNow}. L'appelant a verrouillé la chaîne et vérifié qu'aucune production n'existe pour cette date.
     */
    public Production creerPourWebhook(Chain chain, LocalDate productionDate, Instant now) {
        Production production = creerProduction(chain, productionDate, now);
        creerProductionsDesSuccesseurs(chain.getId(), productionDate, now,
                new java.util.HashSet<>(java.util.Set.of(chain.getId())));
        return production;
    }

    private void processTrigger(JobTrigger trigger, Instant now, ZoneId zone) {
        if (trigger.getTargetType() == TargetType.JOB) {
            log.warn("Déclencheur {} : cible JOB non gérée (chaînes uniquement) au jalon 2", trigger.getId());
            markFired(trigger, now);
            return;
        }

        if (trigger.getScheduleType() == ScheduleType.MANUAL || trigger.getScheduleType() == ScheduleType.WEBHOOK) {
            markFired(trigger, now);
            return;
        }

        Instant from = trigger.getLastFiredAt() != null
                ? trigger.getLastFiredAt()
                : now.minus(Duration.ofHours(properties.getCatchupLookbackHours()));
        boolean firstRun = trigger.getLastFiredAt() == null;

        List<Instant> slots = computeSlots(trigger, from, now, zone, firstRun);
        slots = applyCatchUp(trigger, slots, zone, now);

        for (Instant slot : slots) {
            LocalDate fireDate = LocalDateTime.ofInstant(slot, zone).toLocalDate();
            if (trigger.getCalendar() != null && !calendarService.isOpen(trigger.getCalendar(), fireDate)) {
                log.info("Déclencheur {} : {} fermé au calendrier {}, créneau ignoré",
                        trigger.getId(), fireDate, trigger.getCalendar().getName());
                continue;
            }
            createProductionIfAbsent(trigger, fireDate, slot);
        }
        markFired(trigger, now);
    }

    /**
     * Mise à jour ciblée de {@code last_fired_at} seulement : l'entité {@code trigger}, lue en début de tick,
     * peut être périmée si une publication l'a modifiée pendant que le tick attendait le verrou de la chaîne ;
     * la sauver en entier réécrirait l'ancienne planification. L'entité n'est donc pas modifiée.
     */
    private void markFired(JobTrigger trigger, Instant now) {
        triggerRepository.markFired(trigger.getId(), now);
    }

    /**
     * Sélection des créneaux parqués dans [from, now] selon la politique
     * de rattrapage. Émique : premier passage sans état => selon la politique.
     */
    private List<Instant> applyCatchUp(JobTrigger trigger, List<Instant> slots, ZoneId zone, Instant now) {
        CatchUpPolicy policy = trigger.getCatchUpPolicy() != null ? trigger.getCatchUpPolicy() : CatchUpPolicy.NONE;
        boolean firstRun = trigger.getLastFiredAt() == null;
        switch (policy) {
            case ALL:
                return slots;
            case LATEST:
                if (slots.isEmpty()) {
                    return slots;
                }
                return List.of(slots.get(slots.size() - 1));
            case NONE:
            default:
                if (firstRun) {
                    return List.of(); // premier lancement : on marque l'état, on ne rattrape rien
                }
                // sinon : on garde uniquement les créneaux "récents" (dans le dernier cycle)
                Instant recent = now.minusMillis(properties.getTickMs() * 2L);
                return slots.stream().filter(s -> s.isAfter(recent) || s.equals(recent)).limit(1).toList();
        }
    }

    /** Créneaux : CRON via CronExpression, CYCLIC via fenêtre + pas fixe. */
    private List<Instant> computeSlots(JobTrigger trigger, Instant from, Instant to, ZoneId zone, boolean firstRun) {
        List<Instant> slots = new ArrayList<>();
        int max = properties.getMaxSlotsPerTick();
        if (trigger.getScheduleType() == ScheduleType.CRON) {
            try {
                CronExpression cron = CronExpression.parse(trigger.getCronExpression());
                Instant cursor = from;
                while (slots.size() < max) {
                    ZonedDateTime next = cron.next(ZonedDateTime.ofInstant(cursor, zone));
                    if (next == null) {
                        break;
                    }
                    Instant slot = next.toInstant();
                    if (!slot.isAfter(to)) {
                        slots.add(slot);
                        cursor = slot;
                    } else {
                        break;
                    }
                }
            } catch (IllegalArgumentException e) {
                log.error("Expression cron invalide sur le déclencheur {} : {}",
                        trigger.getId(), trigger.getCronExpression());
            }
        } else if (trigger.getScheduleType() == ScheduleType.CYCLIC) {
            slots.addAll(computeCyclicSlots(trigger, from, to, zone));
        }
        return slots;
    }

    private List<Instant> computeCyclicSlots(JobTrigger trigger, Instant from, Instant to, ZoneId zone) {
        List<Instant> slots = new ArrayList<>();
        int cycle = trigger.getCycleSeconds() != null ? trigger.getCycleSeconds() : 0;
        if (cycle <= 0) {
            return slots;
        }
        LocalTime winStart = trigger.getWindowStartTime() != null ? trigger.getWindowStartTime() : LocalTime.MIN;
        LocalTime winEnd = trigger.getWindowEndTime() != null ? trigger.getWindowEndTime() : LocalTime.MAX.minusNanos(1);

        LocalDate day = LocalDateTime.ofInstant(from, zone).toLocalDate();
        LocalDate lastDay = LocalDateTime.ofInstant(to, zone).toLocalDate();
        int max = properties.getMaxSlotsPerTick();
        while (!day.isAfter(lastDay) && slots.size() < max) {
            Instant start = ZonedDateTime.of(day, winStart, zone).toInstant();
            Instant end = ZonedDateTime.of(day, winEnd, zone).toInstant();
            Duration window = Duration.between(start, end);
            long cyclesInWindow = window.toSeconds() / cycle;
            for (long i = 0; i <= cyclesInWindow && slots.size() < max; i++) {
                Instant slot = start.plusSeconds(cycle * i);
                if (!slot.isAfter(from) || slot.isAfter(to) || slot.isAfter(end)) {
                    continue;
                }
                slots.add(slot);
            }
            day = day.plusDays(1);
        }
        return slots;
    }

    private Production createProductionIfAbsent(JobTrigger trigger, LocalDate fireDate, Instant slot) {
        if (trigger.getTargetType() != TargetType.CHAIN) {
            return null;
        }
        // Verrou de la chaîne avant toute lecture : une publication en cours est attendue, et les étapes
        // copiées ci-dessous sont celles qu'elle a publiées (jamais un mélange ancien/nouveau).
        // Chaîne absente : comportement inchangé, la clé étrangère refusera la production.
        Chain chain = chainRepository.lockById(trigger.getTargetId()).orElseGet(() -> {
            Chain inconnue = new Chain();
            inconnue.setId(trigger.getTargetId());
            return inconnue;
        });
        LocalDate productionDate = dateResolver.resolve(fireDate, trigger);
        Optional<Production> existing = productionRepository.findByChainIdAndDateProduction(trigger.getTargetId(), productionDate);
        if (existing.isPresent()) {
            return existing.get(); // idempotent : une production par (chaîne, date de production)
        }

        Production production = creerProduction(chain, productionDate, slot);
        creerProductionsDesSuccesseurs(chain.getId(), productionDate, slot, new java.util.HashSet<>(java.util.Set.of(chain.getId())));
        return production;
    }

    /** Crée la production (une par chaîne et date, l'appelant a vérifié l'absence) et ses runs WAITING, un par étape active. */
    private Production creerProduction(Chain chain, LocalDate productionDate, Instant slot) {
        Production production = new Production();
        production.setChain(chain);
        production.setDateProduction(productionDate);
        production.setStatus(ProductionStatus.PENDING);
        production.setStartedAt(null);
        production = productionRepository.save(production);

        // Une run par étape active (les étapes retirées ne sont pas copiées), à l'état WAITING
        for (ChainStep step : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())) {
            Run run = new Run();
            run.setProduction(production);
            run.setChainStep(step);
            run.setJob(step.getJob());
            run.setScheduledAt(slot);
            run.setStatus(RunStatus.WAITING);
            run.setAttempt(0);
            if (sautsPrevus.consommer(step.getId(), productionDate) > 0) {
                // saut prévu par un opérateur pour cette date : le run naît sauté (compté comme terminé pour l'aval)
                run.setStatus(RunStatus.SKIPPED);
                run.setSkippedByOperator(true);
                run.setEndedAt(Instant.now());
                run.setDetails("sauté par l'opérateur (saut prévu pour le " + productionDate + ")");
            }
            runRepository.save(run);
        }
        log.info("Production {} créée pour la chaîne {} (date de production {})",
                production.getId(), chain.getId(), productionDate);
        // un seul événement pour la production et ses runs WAITING (le client relit les runs), après le commit
        temps.publier(EvenementTempsReel.production(chain.getId(), production.getId(),
                ProductionStatus.PENDING.name(), null));
        return production;
    }

    /**
     * Liens entre applications : la production de {@code chaineId} vient d'être créée pour {@code date}. Chaque chaîne
     * d'arrivée B d'un lien {@code chaineId → B} qui n'a AUCUN déclencheur propre actif (un déclencheur MANUAL ne
     * déclenche jamais seul, il ne compte pas) reçoit sa production pour la MÊME date (sans décalage de date de
     * production), si elle n'existe pas déjà (idempotent) ; B ayant ses déclencheurs, ils créent la production comme avant.
     * La barrière d'exécution est dans {@code RunScheduler}. Verrou : la chaîne de départ est déjà verrouillée, les
     * suivantes le sont l'une après l'autre en parcourant le graphe (acyclique) du départ vers l'arrivée.
     */
    private void creerProductionsDesSuccesseurs(Long chaineId, LocalDate date, Instant slot, java.util.Set<Long> visitees) {
        for (ChainLink lien : linkRepository.findByFromChainId(chaineId)) {
            Long cibleId = lien.getToChainId();
            if (!visitees.add(cibleId)) {
                continue;
            }
            boolean aSesDeclencheurs = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, cibleId).stream()
                    .anyMatch(t -> Boolean.TRUE.equals(t.getEnabled()) && t.getScheduleType() != ScheduleType.MANUAL
                            && t.getScheduleType() != ScheduleType.WEBHOOK);
            if (aSesDeclencheurs) {
                continue;
            }
            Optional<Chain> cible = chainRepository.lockById(cibleId);
            if (cible.isEmpty() || productionRepository.findByChainIdAndDateProduction(cibleId, date).isPresent()) {
                continue;
            }
            creerProduction(cible.get(), date, slot);
            log.info("Production de la chaîne {} créée par le lien depuis la chaîne {} (date {})", cibleId, chaineId, date);
            creerProductionsDesSuccesseurs(cibleId, date, slot, visitees);
        }
    }
}
