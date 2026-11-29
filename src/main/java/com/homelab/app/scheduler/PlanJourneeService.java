package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.execution.lecture.InstantaneMagasin;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.scheduler.run.DependanceLegere;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Plan de la journée de production (#267, écran Exploitation) : une voie par application de la portée qui a un déclencheur
 * CRON/CYCLIC ouvert ce jour-là ou une production à cette date. Prévu = premier créneau du jour et durée habituelle de
 * l'application (chemin le plus long de ses étapes, chaque job comptant sa durée prévue {@link ExpectedDurationService}) ;
 * réel = dernière occurrence de la production de la date ; une application cyclique liste ses occurrences. Lecture seule,
 * magasin (mode redis) puis tables, le magasin l'emportant.
 */
@Service
public class PlanJourneeService {

    public record Fenetre(Instant debut, Instant fin) {
    }

    public record Reel(Instant debut, Instant fin, String statut) {
    }

    public record Occurrence(Instant debut, String statut) {
    }

    public record Cycle(long periodeMs, List<Occurrence> occurrences) {
    }

    public record Voie(long chaineId, String application, String environnement, Long productionId, String statut,
                       Fenetre prevu, Reel reel, Instant echeance, Cycle cycle) {
    }

    public record Plan(LocalDate dateProduction, Fenetre fenetre, Instant maintenant, List<Voie> voies) {
    }

    /** Occurrences listées au plus par voie (les plus récentes) : un cyclique rapide en produit des milliers par jour. */
    static final int OCCURRENCES_MAX = 500;
    /** Durée prévue d'un job gardée en mémoire (elle bouge lentement, la lire pour chaque job de chaque voie coûte cher). */
    private static final long CACHE_DUREES_NS = 5 * 60 * 1_000_000_000L;

    private record Prod(long id, long chaineId, int occurrence, ProductionStatus statut, Instant prevueLe, Instant debut,
                        Instant fin) {
    }

    private record DureeEnCache(long expireNs, Optional<Long> secondes) {
    }

    private final ChainRepository chaines;
    private final ChainStepRepository etapes;
    private final ChainDependencyRepository dependances;
    private final JobTriggerRepository declencheurs;
    private final ProductionRepository productions;
    private final TriggerScheduler creneaux;
    private final CalendarService calendriers;
    private final ExpectedDurationService durees;
    private final InstantaneMagasin magasin;
    private final ClockService clock;
    private final com.homelab.app.repository.EcheanceApplicationRepository echeances;
    // shortcut: cache sans borne de taille (un job = une entrée), à borner si le nombre de jobs explose
    private final Map<Long, DureeEnCache> cacheDurees = new ConcurrentHashMap<>();

    public PlanJourneeService(ChainRepository chaines, ChainStepRepository etapes, ChainDependencyRepository dependances,
                              JobTriggerRepository declencheurs, ProductionRepository productions, TriggerScheduler creneaux,
                              CalendarService calendriers, ExpectedDurationService durees, InstantaneMagasin magasin,
                              ClockService clock, com.homelab.app.repository.EcheanceApplicationRepository echeances) {
        this.echeances = echeances;
        this.chaines = chaines;
        this.etapes = etapes;
        this.dependances = dependances;
        this.declencheurs = declencheurs;
        this.productions = productions;
        this.creneaux = creneaux;
        this.calendriers = calendriers;
        this.durees = durees;
        this.magasin = magasin;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Plan plan(LocalDate date, Long environmentId, Predicate<Chain> lisible) {
        ZoneId zone = clock.zone();
        Instant debutJour = date.atStartOfDay(zone).toInstant();
        Instant finJour = date.plusDays(1).atStartOfDay(zone).toInstant();

        List<Chain> portee = chaines.findAll().stream()
                .filter(c -> (environmentId == null || environmentId.equals(c.getEnvironmentId())) && lisible.test(c))
                .toList();
        Set<Long> ids = portee.stream().map(Chain::getId).collect(Collectors.toSet());

        Map<Long, List<JobTrigger>> parChaine = new HashMap<>();
        for (JobTrigger t : declencheurs.findByEnabledTrue()) {
            if (t.getTargetType() == TargetType.CHAIN && ids.contains(t.getTargetId())
                    && (t.getScheduleType() == ScheduleType.CRON || t.getScheduleType() == ScheduleType.CYCLIC)
                    && (t.getCalendar() == null || calendriers.isOpen(t.getCalendar(), date))) {
                parChaine.computeIfAbsent(t.getTargetId(), k -> new ArrayList<>()).add(t);
            }
        }
        Map<Long, List<Prod>> prods = productionsDuJour(date, ids);
        Map<Long, Instant> limites = heuresLimites(date, ids);

        List<Voie> voies = new ArrayList<>();
        for (Chain c : portee) {
            List<JobTrigger> ts = parChaine.getOrDefault(c.getId(), List.of());
            List<Prod> ps = prods.getOrDefault(c.getId(), List.of());
            if (ts.isEmpty() && ps.isEmpty()) {
                continue;
            }
            Instant premier = null;
            Long periode = null;
            for (JobTrigger t : ts) {
                Instant creneau = creneaux.prochainCreneau(t, debutJour.minusNanos(1), zone);
                if (creneau != null && creneau.isBefore(finJour) && (premier == null || creneau.isBefore(premier))) {
                    premier = creneau;
                }
                if (t.getScheduleType() == ScheduleType.CYCLIC && t.getCycleSeconds() != null && t.getCycleSeconds() > 0) {
                    periode = periode == null ? t.getCycleSeconds() * 1000L : Math.min(periode, t.getCycleSeconds() * 1000L);
                }
            }
            Fenetre prevu = premier == null ? null : new Fenetre(premier, premier.plusSeconds(dureeHabituelle(c.getId())));
            Prod derniere = ps.stream().max(Comparator.comparingInt(Prod::occurrence).thenComparingLong(Prod::id)).orElse(null);
            Reel reel = derniere == null || derniere.debut() == null ? null
                    : new Reel(derniere.debut(), derniere.fin(), derniere.statut().name());
            Cycle cycle = periode == null ? null : new Cycle(periode, ps.stream()
                    .sorted(Comparator.comparingInt(Prod::occurrence).reversed()).limit(OCCURRENCES_MAX)
                    .sorted(Comparator.comparingInt(Prod::occurrence))
                    .map(p -> new Occurrence(p.debut() != null ? p.debut() : p.prevueLe(), p.statut().name())).toList());
            voies.add(new Voie(c.getId(), c.getName(), c.getEnvironmentCode(), derniere == null ? null : derniere.id(),
                    derniere == null ? "WAITING" : derniere.statut().name(), prevu, reel, limites.get(c.getId()), cycle));
        }
        voies.sort(Comparator.comparing((Voie v) -> v.prevu() == null ? null : v.prevu().debut(),
                Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Voie::application));
        return new Plan(date, new Fenetre(debutJour, finJour), clock.now(), voies);
    }

    /** Premier créneau CRON/CYCLIC de l'application à cette date (calendrier ouvert), {@code null} sans créneau. */
    public Instant premierCreneau(long chaine, LocalDate date) {
        ZoneId zone = clock.zone();
        Instant debutJour = date.atStartOfDay(zone).toInstant();
        Instant finJour = date.plusDays(1).atStartOfDay(zone).toInstant();
        Instant premier = null;
        for (JobTrigger t : declencheurs.findByTargetTypeAndTargetId(TargetType.CHAIN, chaine)) {
            if (!Boolean.TRUE.equals(t.getEnabled())
                    || (t.getScheduleType() != ScheduleType.CRON && t.getScheduleType() != ScheduleType.CYCLIC)
                    || (t.getCalendar() != null && !calendriers.isOpen(t.getCalendar(), date))) {
                continue;
            }
            Instant c = creneaux.prochainCreneau(t, debutJour.minusNanos(1), zone);
            if (c != null && c.isBefore(finJour) && (premier == null || c.isBefore(premier))) {
                premier = c;
            }
        }
        return premier;
    }

    /** Heure limite HEURE la plus proche de chaque application pour la date (champ {@code echeance} des voies). */
    private Map<Long, Instant> heuresLimites(LocalDate date, Set<Long> idsChaines) {
        Map<Long, Instant> m = new HashMap<>();
        if (idsChaines.isEmpty()) {
            return m;
        }
        for (com.homelab.app.domain.EcheanceApplication e : echeances.findByChainIdInOrderById(idsChaines)) {
            if (e.getType() != com.homelab.app.domain.EcheanceApplication.Type.HEURE
                    || (e.getCalendrier() != null && !calendriers.isOpen(e.getCalendrier(), date))) {
                continue;
            }
            Instant limite = date.plusDays(e.getDecalageJours()).atTime(java.time.LocalTime.parse(e.getHeure()))
                    .atZone(clock.zone()).toInstant();
            m.merge(e.getChainId(), limite, (a, b) -> a.isBefore(b) ? a : b);
        }
        return m;
    }

    /** Productions de la date par chaîne : tables, puis magasin qui l'emporte (même id). */
    private Map<Long, List<Prod>> productionsDuJour(LocalDate date, Set<Long> chainesVoulues) {
        Map<Long, Prod> parId = new HashMap<>();
        for (Object[] l : productions.duJour(date)) {
            long chaine = ((Number) l[1]).longValue();
            if (chainesVoulues.contains(chaine)) {
                long id = ((Number) l[0]).longValue();
                parId.put(id, new Prod(id, chaine, ((Number) l[2]).intValue(), (ProductionStatus) l[3], (Instant) l[4],
                        (Instant) l[5], (Instant) l[6]));
            }
        }
        for (ProductionVue v : magasin.productions()) {
            if (date.equals(v.date()) && chainesVoulues.contains(v.chaineId())) {
                parId.put(v.id(), new Prod(v.id(), v.chaineId(), v.occurrence(), v.statut(), v.prevueLe(), v.debut(), v.fin()));
            }
        }
        return parId.values().stream().collect(Collectors.groupingBy(Prod::chaineId));
    }

    /** Chemin le plus long des étapes actives, chaque étape comptant la durée prévue de son job (0 si inconnue), en secondes. */
    private long dureeHabituelle(long chaine) {
        return cheminCritique(chaine, (etape, job) -> dureePrevue(job));
    }

    /** Étapes actives d'une application : job de chaque étape et prérequis (actifs). */
    public record Graphe(Map<Long, Long> jobDeLEtape, Map<Long, List<Long>> prerequis) {
    }

    public Graphe graphe(long chaine) {
        Map<Long, Long> jobDeLEtape = new HashMap<>();
        etapes.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chaine)
                .forEach(e -> jobDeLEtape.put(e.getId(), e.getJob().getId()));
        Map<Long, List<Long>> prerequis = new HashMap<>();
        for (DependanceLegere d : dependances.dependancesLegeres(chaine)) {
            if (!d.prerequisRetire() && jobDeLEtape.containsKey(d.etapeId())) {
                prerequis.computeIfAbsent(d.etapeId(), k -> new ArrayList<>()).add(d.prerequisId());
            }
        }
        return new Graphe(jobDeLEtape, prerequis);
    }

    /**
     * Chemin le plus long (secondes) des étapes actives de l'application, chaque étape pesant {@code duree(etape, job)} :
     * durée habituelle pour le plan, durée restante pour l'estimation d'une échéance.
     */
    public long cheminCritique(long chaine, java.util.function.BiFunction<Long, Long, Long> duree) {
        return cheminCritique(graphe(chaine), duree);
    }

    public long cheminCritique(Graphe g, java.util.function.BiFunction<Long, Long, Long> duree) {
        Map<Long, Long> fin = new HashMap<>();
        long max = 0;
        for (Long e : g.jobDeLEtape().keySet()) {
            max = Math.max(max, finAuPlusTot(e, g, duree, fin, new java.util.HashSet<>()));
        }
        return max;
    }

    private long finAuPlusTot(Long etape, Graphe g, java.util.function.BiFunction<Long, Long, Long> duree, Map<Long, Long> fin,
                              Set<Long> enCours) {
        Long connue = fin.get(etape);
        if (connue != null) {
            return connue;
        }
        if (!enCours.add(etape)) {
            return 0; // cycle (refusé à la conception) : on ne boucle pas
        }
        long debut = 0;
        for (Long p : g.prerequis().getOrDefault(etape, List.of())) {
            if (g.jobDeLEtape().containsKey(p)) {
                debut = Math.max(debut, finAuPlusTot(p, g, duree, fin, enCours));
            }
        }
        long resultat = debut + Math.max(0, duree.apply(etape, g.jobDeLEtape().get(etape)));
        fin.put(etape, resultat);
        return resultat;
    }

    /** Durée prévue d'un job en secondes (0 si inconnue), gardée 5 min en mémoire. */
    public long dureePrevue(long job) {
        long maintenant = System.nanoTime();
        DureeEnCache c = cacheDurees.get(job);
        if (c == null || maintenant - c.expireNs() >= 0) {
            c = new DureeEnCache(maintenant + CACHE_DUREES_NS, durees.expectedSeconds(job));
            cacheDurees.put(job, c);
        }
        return c.secondes().orElse(0L);
    }
}
