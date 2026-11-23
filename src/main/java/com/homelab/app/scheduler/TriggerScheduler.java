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
    private final SchedulerMetrics metrics;
    /** Une transaction indépendante par déclencheur : l'échec de l'un n'annule pas les autres. */
    private final TransactionTemplate perTriggerTx;

    public TriggerScheduler(JobTriggerRepository triggerRepository, ProductionRepository productionRepository,
                            RunRepository runRepository, ChainStepRepository stepRepository,
                            ChainRepository chainRepository,
                            CalendarService calendarService, ProductionDateResolver dateResolver,
                            SchedulerProperties properties, PlatformTransactionManager txManager,
                            PublicateurTempsReel temps, ChainLinkRepository linkRepository,
                            com.homelab.app.repository.SautEtapePrevuRepository sautsPrevus,
                            SchedulerMetrics metrics) {
        this.metrics = metrics;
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

    /** Fencing du lease moteur (absent dans les tests qui construisent le moteur à la main : aucune vérification). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LeaseService leaseService;

    private void verifierFencing() {
        if (leaseService != null) {
            leaseService.verifierFencing();
        }
    }

    /** Pools bornés de création (absent dans les tests qui construisent le moteur à la main : séquentiel). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PoolsMoteur pools;

    /**
     * Appelé à chaque passage. Les déclencheurs sont regroupés en lots de {@code scheduler.creation-lot} (même chaîne = même
     * lot, composantes connexes du graphe des liens jamais coupées entre deux lots, ordre croissant des chaînes : les verrous de ligne {@code chain} sont pris dans un ordre stable) ; un lot = UNE
     * transaction, donc un seul commit (fsync) pour toutes ses productions et leurs runs. Les lots sont traités en parallèle
     * sur le pool de création ({@code scheduler.creation-threads}) ; chaque tâche verrouille la ligne de SA chaîne d'abord.
     * Si un lot échoue (contrainte, interblocage, chaîne supprimée), il est annulé en entier puis rejoué déclencheur par
     * déclencheur, chacun dans sa propre transaction : l'échec de l'un n'affecte pas les autres. L'idempotence est celle de
     * toujours (unicité chaîne/date/occurrence, {@code lastFiredAt}) et le passage reste exclusif (lease + verrou du tick).
     */
    public void computeProductions(Instant now) {
        creneauxBloques.set(false);
        ZoneId zone = ZoneId.of(properties.getTimezone());
        List<JobTrigger> actifs = new ArrayList<>(triggerRepository.findByEnabledTrue());
        // #147 : un déclencheur sans créneau dans ]marque ; horizon] n'a rien à faire. Il est écarté dès la lecture groupée :
        // ni transaction, ni relecture une à une (260 000 relectures avec calendrier en 3 min à 200 000 jobs), ni écriture.
        // Même test que processTrigger (qui le refait sur la ligne relue, à jour) : une publication concurrente est vue au
        // passage suivant, comme avant.
        Instant horizonDuPassage = now.plusMillis(properties.getCreneaux().getAnticipationMs());
        actifs.removeIf(t -> sansCreneau(t, horizonDuPassage, zone));
        // composantes connexes du graphe des liens : une production créée sur une chaîne crée aussi celles de ses successeurs
        // (donc verrouille leurs lignes) ; deux lots parallèles ne doivent jamais se partager de chaîne liée, sinon ils
        // pourraient se verrouiller en sens inverse (interblocage). Une composante n'est jamais coupée entre deux lots.
        java.util.Map<Long, Long> racine = composantesDesLiens();
        java.util.function.Function<JobTrigger, Long> composante = t -> t.getTargetId() == null ? Long.MAX_VALUE
                : racine.getOrDefault(t.getTargetId(), t.getTargetId());
        actifs.sort(java.util.Comparator
                .comparing(composante)
                .thenComparing((JobTrigger t) -> t.getTargetId() == null ? Long.MAX_VALUE : t.getTargetId())
                .thenComparing(JobTrigger::getId));
        int taille = Math.max(1, properties.getCreationLot());
        List<List<Long>> lots = new ArrayList<>();
        List<Long> courant = new ArrayList<>();
        Long derniereComposante = null;
        for (JobTrigger t : actifs) {
            Long c = composante.apply(t);
            boolean memeComposante = java.util.Objects.equals(derniereComposante, c);
            if (courant.size() >= taille && !memeComposante) {
                lots.add(courant);
                courant = new ArrayList<>();
            }
            courant.add(t.getId());
            derniereComposante = c;
        }
        if (!courant.isEmpty()) {
            lots.add(courant);
        }
        java.util.concurrent.ExecutorService pool = pools != null ? pools.creation() : null;
        if (pool == null || lots.size() < 2) {
            lots.forEach(lot -> traiterLot(lot, now, zone));
            couvertJusqua = now.plusMillis(properties.getCreneaux().getAnticipationMs());
            return;
        }
        List<java.util.concurrent.Future<?>> futurs = new ArrayList<>();
        for (List<Long> lot : lots) {
            futurs.add(pool.submit(() -> traiterLot(lot, now, zone)));
        }
        for (java.util.concurrent.Future<?> f : futurs) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException e) {
                log.error("Création des productions en échec", e.getCause());
            }
        }
        couvertJusqua = now.plusMillis(properties.getCreneaux().getAnticipationMs());
    }

    /** Horizon des créneaux évalués par le dernier passage complet de {@link #computeProductions} (maintenant + anticipation). */
    private volatile Instant couvertJusqua = Instant.EPOCH;
    /** Vrai si le dernier passage a laissé un créneau à venir non créé (cycle précédent encore actif) : à réévaluer à l'heure. */
    private final java.util.concurrent.atomic.AtomicBoolean creneauxBloques = new java.util.concurrent.atomic.AtomicBoolean();

    /** Horizon (inclus) jusqu'où le dernier passage a créé les créneaux : sert au réveil à l'heure à savoir si la création est faite. */
    public Instant couvertJusqua() {
        return couvertJusqua;
    }

    /** Un créneau à venir n'a pas pu être anticipé au dernier passage : le réveil doit le réévaluer à son heure. */
    public boolean creneauxBloques() {
        return creneauxBloques.get();
    }

    /** Chaîne -> plus petit id de sa composante connexe (liens non orientés) ; les chaînes sans lien en sont absentes. */
    private java.util.Map<Long, Long> composantesDesLiens() {
        java.util.Map<Long, Long> parent = new java.util.HashMap<>();
        for (ChainLink lien : linkRepository.findAll()) {
            Long x = trouver(parent, lien.getFromChainId());
            Long y = trouver(parent, lien.getToChainId());
            if (!x.equals(y)) {
                parent.put(Math.max(x, y), Math.min(x, y));
            }
        }
        java.util.Map<Long, Long> racines = new java.util.HashMap<>();
        for (Long id : new ArrayList<>(parent.keySet())) {
            racines.put(id, trouver(parent, id));
        }
        return racines;
    }

    private static Long trouver(java.util.Map<Long, Long> parent, Long id) {
        Long courant = id;
        while (parent.containsKey(courant) && !parent.get(courant).equals(courant)) {
            courant = parent.get(courant);
        }
        parent.putIfAbsent(courant, courant);
        return courant;
    }

    private void traiterLot(List<Long> lot, Instant now, ZoneId zone) {
        try {
            perTriggerTx.executeWithoutResult(status -> {
                verifierFencing(); // dans la transaction : une production n'est jamais créée par une réplique sans le lease
                lot.forEach(id -> traiterDansLaTransaction(id, now, zone));
            });
        } catch (LeasePerdu e) {
            log.debug("Lot de {} déclencheurs refusé : {}", lot.size(), e.getMessage());
            return;
        } catch (Exception e) {
            if (lot.size() == 1) {
                log.error("Erreur sur le déclencheur {}, les autres déclencheurs ne sont pas affectés", lot.get(0), e);
                return;
            }
            if (metrics != null) {
                metrics.creationLotRejoue();
            }
            log.warn("Lot de {} déclencheurs annulé ({}), rejoué un par un", lot.size(), e.toString());
            for (Long id : lot) {
                try {
                    perTriggerTx.executeWithoutResult(status -> {
                        verifierFencing();
                        traiterDansLaTransaction(id, now, zone);
                    });
                } catch (LeasePerdu e2) {
                    log.debug("Déclencheur {} refusé : {}", id, e2.getMessage());
                    return;
                } catch (Exception e2) {
                    log.error("Erreur sur le déclencheur {}, les autres déclencheurs ne sont pas affectés", id, e2);
                }
            }
        }
    }

    private void traiterDansLaTransaction(Long triggerId, Instant now, ZoneId zone) {
        triggerRepository.findById(triggerId)
                .filter(t -> Boolean.TRUE.equals(t.getEnabled()))
                .ifPresent(t -> processTrigger(t, now, zone));
    }

    /**
     * Instant du prochain créneau (strictement après {@code apres}) d'un déclencheur CRON ou CYCLIC actif sur une chaîne, ou
     * vide s'il n'y en a aucun. Même calcul que les créneaux évalués par {@link #computeProductions} (cron, fenêtre et pas du
     * cyclique) ; le calendrier n'est pas consulté : un réveil sur un jour fermé ne fait rien. Sert au réveil à l'heure exacte.
     */
    public Optional<Instant> prochainCreneau(Instant apres) {
        ZoneId zone = ZoneId.of(properties.getTimezone());
        Instant meilleur = null;
        for (JobTrigger t : triggerRepository.findByEnabledTrue()) {
            Instant c = prochainCreneau(t, apres, zone);
            if (c != null && (meilleur == null || c.isBefore(meilleur))) {
                meilleur = c;
            }
        }
        return Optional.ofNullable(meilleur);
    }

    /** Prochain créneau d'un déclencheur après {@code apres} (null : aucun). Visible pour les tests. */
    public Instant prochainCreneau(JobTrigger trigger, Instant apres, ZoneId zone) {
        if (trigger.getTargetType() != TargetType.CHAIN || !Boolean.TRUE.equals(trigger.getEnabled())) {
            return null;
        }
        if (trigger.getScheduleType() == ScheduleType.CRON) {
            try {
                ZonedDateTime next = CronExpression.parse(trigger.getCronExpression())
                        .next(ZonedDateTime.ofInstant(apres, zone));
                return next == null ? null : next.toInstant();
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
        if (trigger.getScheduleType() != ScheduleType.CYCLIC) {
            return null;
        }
        int cycle = trigger.getCycleSeconds() != null ? trigger.getCycleSeconds() : 0;
        if (cycle <= 0) {
            return null;
        }
        LocalTime winStart = trigger.getWindowStartTime() != null ? trigger.getWindowStartTime() : LocalTime.MIN;
        LocalTime winEnd = trigger.getWindowEndTime() != null ? trigger.getWindowEndTime() : LocalTime.MAX.minusNanos(1);
        LocalDate jour = LocalDateTime.ofInstant(apres, zone).toLocalDate();
        // horizon : scheduler.creneaux.horizon-cyclique-jours (3 par défaut)
        for (int i = 0; i < properties.getCreneaux().getHorizonCycliqueJours(); i++, jour = jour.plusDays(1)) {
            Instant debut = ZonedDateTime.of(jour, winStart, zone).toInstant();
            Instant fin = ZonedDateTime.of(jour, winEnd, zone).toInstant();
            // premier indice k tel que debut + k * cycle > apres (mêmes bornes que computeCyclicSlots : slot <= fin)
            long ecart = Duration.between(debut, apres).toMillis();
            long k = ecart < 0 ? 0 : (ecart / (cycle * 1000L)) + 1;
            Instant slot = debut.plusSeconds(cycle * k);
            if (!slot.isAfter(apres)) {
                slot = slot.plusSeconds(cycle);
            }
            if (!slot.isAfter(fin)) {
                return slot;
            }
        }
        return null;
    }

    /** Lancement manuel : contourne calendar et créneaux. */
    @Transactional
    public Production fireNow(JobTrigger trigger, Instant now) {
        LocalDate fireDate = LocalDateTime.ofInstant(now, ZoneId.of(properties.getTimezone())).toLocalDate();
        // lancement manuel : toujours idempotent par (chaîne, date), même sur un déclencheur CYCLIC
        return createProductionIfAbsent(trigger, fireDate, now, false, now);
    }

    /**
     * Création d'une production par un appel de webhook : mêmes runs et mêmes productions liées que le tick ou
     * {@link #fireNow}. L'appelant a verrouillé la chaîne et vérifié qu'aucune production n'existe pour cette date.
     */
    public Production creerPourWebhook(Chain chain, LocalDate productionDate, Instant now) {
        Production production = creerProduction(chain, productionDate, 0, now, now);
        creerProductionsDesSuccesseurs(chain.getId(), productionDate, 0, now, now,
                new java.util.HashSet<>(java.util.Set.of(chain.getId())));
        return production;
    }

    /** Vrai si ce déclencheur, lu tel quel, n'a aucun créneau à évaluer dans ]marque ; horizon] (rien à créer ni à marquer). */
    private boolean sansCreneau(JobTrigger trigger, Instant horizon, ZoneId zone) {
        if (trigger.getTargetType() != TargetType.CHAIN || trigger.getLastFiredAt() == null) {
            return false;
        }
        if (trigger.getScheduleType() != ScheduleType.CRON && trigger.getScheduleType() != ScheduleType.CYCLIC) {
            return false;
        }
        return computeSlots(trigger, trigger.getLastFiredAt(), horizon, zone, false).isEmpty();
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

        // créneaux de ]dernière marque ; maintenant + anticipation] : les passés suivent la politique de rattrapage comme
        // toujours, les futurs (créneaux anticipés) sont matérialisés d'avance, sans rattrapage (rien n'est manqué)
        Instant horizon = now.plusMillis(properties.getCreneaux().getAnticipationMs());
        List<Instant> tous = computeSlots(trigger, from, horizon, zone, firstRun);
        if (tous.isEmpty() && !firstRun) {
            // aucun créneau dans ]marque ; horizon] : laisser la marque où elle est ne change rien (le prochain passage refait le
            // même calcul depuis la même marque), et évite une écriture de job_trigger par déclencheur et par passage (#147 :
            // 1 500 UPDATE/s pour 3 800 déclencheurs à 200 000 jobs)
            return;
        }
        boolean tronque = tous.size() >= properties.getMaxSlotsPerTick();
        List<Instant> passes = new ArrayList<>();
        List<Instant> futurs = new ArrayList<>();
        for (Instant slot : tous) {
            (slot.isAfter(now) ? futurs : passes).add(slot);
        }
        if (tronque) {
            futurs.clear(); // marque posée à maintenant (comme avant) : les suivants sont évalués au passage suivant
        }
        passes = applyCatchUp(trigger, passes, zone, now);

        for (Instant slot : passes) {
            LocalDate fireDate = LocalDateTime.ofInstant(slot, zone).toLocalDate();
            if (trigger.getCalendar() != null && !calendarService.isOpen(trigger.getCalendar(), fireDate)) {
                log.info("Déclencheur {} : {} fermé au calendrier {}, créneau ignoré",
                        trigger.getId(), fireDate, trigger.getCalendar().getName());
                continue;
            }
            createProductionIfAbsent(trigger, fireDate, slot, trigger.getScheduleType() == ScheduleType.CYCLIC, now);
        }
        Instant marque = tronque ? now : horizon;
        for (Instant slot : futurs) {
            LocalDate fireDate = LocalDateTime.ofInstant(slot, zone).toLocalDate();
            if (trigger.getCalendar() != null && !calendarService.isOpen(trigger.getCalendar(), fireDate)) {
                continue; // jour fermé : même décision qu'à l'heure du créneau, rien n'est créé
            }
            boolean cycle = trigger.getScheduleType() == ScheduleType.CYCLIC;
            if (createProductionIfAbsent(trigger, fireDate, slot, cycle, now) == null && cycle) {
                // cycle précédent encore actif : la décision se prend à l'heure du créneau (il peut finir d'ici là). La marque
                // s'arrête juste avant, le créneau reste donc dû et sera réévalué (comme avant l'anticipation)
                marque = slot.minusMillis(1);
                creneauxBloques.set(true);
                break;
            }
        }
        if (!marque.equals(trigger.getLastFiredAt())) {
            markFired(trigger, marque); // cyclique bloqué : même marque qu'au passage précédent, rien à écrire (#147)
        }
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

    /**
     * @param cycle créneau d'un déclencheur CYCLIC : une nouvelle occurrence par cycle (sauf cycle précédent actif,
     *              auquel cas rien n'est créé et le résultat est nul) ; sinon idempotent par (chaîne, date de production)
     */
    private Production createProductionIfAbsent(JobTrigger trigger, LocalDate fireDate, Instant slot, boolean cycle, Instant now) {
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
        Optional<Production> existing = productionRepository.findFirstByChainIdAndDateProductionOrderByOccurrenceDesc(
                trigger.getTargetId(), productionDate);
        int occurrence = 0;
        if (existing.isPresent()) {
            if (!cycle) {
                return existing.get(); // idempotent : CRON, manuel, webhook = une production par (chaîne, date)
            }
            // CYCLIC : un cycle ne chevauche jamais le précédent (comme VTOM, on attend la fin) ; sinon nouvelle occurrence
            if (productionRepository.existsByChainIdAndStatusIn(chain.getId(),
                    List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING))) {
                log.debug("Déclencheur {} : cycle de {} ignoré, la chaîne {} a encore une production active",
                        trigger.getId(), slot, chain.getId());
                if (slot.isAfter(now)) {
                    return null; // créneau à venir : pas encore perdu, réévalué à son heure (voir processTrigger)
                }
                metrics.cycleSaute(chain.getEnvironmentCode() != null ? chain.getEnvironmentCode() : "?",
                        String.valueOf(chain.getName()));
                return null;
            }
            occurrence = existing.get().getOccurrence() + 1;
        }

        Production production = creerProduction(chain, productionDate, occurrence, slot, now);
        creerProductionsDesSuccesseurs(chain.getId(), productionDate, occurrence, slot, now,
                new java.util.HashSet<>(java.util.Set.of(chain.getId())));
        return production;
    }

    /** Crée la production (une par chaîne et date, l'appelant a vérifié l'absence) et ses runs WAITING, un par étape active. */
    private Production creerProduction(Chain chain, LocalDate productionDate, int occurrence, Instant slot, Instant now) {
        Production production = new Production();
        if (slot.isAfter(now)) {
            production.setScheduledAt(slot); // création anticipée : aucun run ne démarre avant cet instant
            if (metrics != null) {
                metrics.productionAnticipee();
            }
        }
        production.setChain(chain);
        production.setDateProduction(productionDate);
        production.setOccurrence(occurrence);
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
            // un saut prévu vaut pour la date de production : il n'est consommé que par la première occurrence (rang 0)
            if (occurrence == 0 && sautsPrevus.consommer(step.getId(), productionDate) > 0) {
                // saut prévu par un opérateur pour cette date : le run naît sauté (compté comme terminé pour l'aval)
                run.setStatus(RunStatus.SKIPPED);
                run.setSkippedByOperator(true);
                run.setEndedAt(Instant.now());
                run.setFinEnregistreeLe(run.getEndedAt());
                run.setDetails("sauté par l'opérateur (saut prévu pour le " + productionDate + ")");
            }
            runRepository.save(run);
        }
        log.info("Production {} créée pour la chaîne {} (date de production {}, occurrence {})",
                production.getId(), chain.getId(), productionDate, occurrence);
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
    private void creerProductionsDesSuccesseurs(Long chaineId, LocalDate date, int occurrence, Instant slot, Instant now,
                                                java.util.Set<Long> visitees) {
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
            // la fille d'un lien reprend l'occurrence de sa source (un cycle de A déclenche un cycle de B)
            if (cible.isEmpty() || productionRepository.findByChainIdAndDateProductionAndOccurrence(cibleId, date, occurrence).isPresent()) {
                continue;
            }
            creerProduction(cible.get(), date, occurrence, slot, now);
            log.info("Production de la chaîne {} créée par le lien depuis la chaîne {} (date {}, occurrence {})",
                    cibleId, chaineId, date, occurrence);
            creerProductionsDesSuccesseurs(cibleId, date, occurrence, slot, now, visitees);
        }
    }
}
