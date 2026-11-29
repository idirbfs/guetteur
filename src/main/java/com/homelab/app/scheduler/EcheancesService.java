package com.homelab.app.scheduler;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.EcheanceApplication;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.lecture.InstantaneMagasin;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.execution.lecture.RunVue;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EcheanceApplicationRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.web.RequeteInvalide;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Échéances des applications (#268, écran Exploitation). Une échéance HEURE exige que la production de la date finisse avant
 * {@code heure} (+ {@code decalageJours}) ; une échéance CYCLE que chaque occurrence finisse en moins de {@code dureeMaxMs}.
 * La fin estimée d'une production en cours = maintenant + chemin critique des durées restantes (durée prévue des jobs,
 * diminuée du temps déjà passé pour un run en cours) ; une production bloquée par un échec suppose une reprise immédiate
 * ({@code REPRISE_MAINTENANT}). Lecture : magasin (mode redis) puis tables, le magasin l'emportant.
 */
@Service
public class EcheancesService {

    public static final int MAX_PAR_APPLICATION = 20;

    public record Definition(Long id, String libelle, String type, String heure, Integer decalageJours, Long dureeMaxMs,
                             String calendrier) {
    }

    public record Etat(long echeanceId, long chaineId, String application, String libelle, String type, Instant debut,
                       Instant limite, Instant finEstimee, Instant finReelle, Long margeMs, double avancement,
                       String hypothese, String etat) {

        public boolean menacee() {
            return "MENACEE".equals(etat) || "MANQUEE".equals(etat);
        }
    }

    public record Reponse(Instant miseAJour, List<Etat> echeances) {
    }

    /** Production de la date vue par l'estimation : statut, bornes, runs par étape (dernier run de chaque étape). */
    private record Prod(ProductionStatus statut, Instant debut, Instant fin, Map<Long, RunStatus> statutParEtape,
                        Map<Long, Instant> debutParEtape) {
    }

    private final EcheanceApplicationRepository repository;
    private final ChainRepository chaines;
    private final CalendarRepository calendriers;
    private final CalendarService calendarService;
    private final ProductionRepository productions;
    private final RunRepository runs;
    private final PlanJourneeService plan;
    private final InstantaneMagasin magasin;
    private final AuditService audit;
    private final ClockService clock;

    public EcheancesService(EcheanceApplicationRepository repository, ChainRepository chaines, CalendarRepository calendriers,
                            CalendarService calendarService, ProductionRepository productions, RunRepository runs,
                            PlanJourneeService plan, InstantaneMagasin magasin, AuditService audit, ClockService clock) {
        this.repository = repository;
        this.chaines = chaines;
        this.calendriers = calendriers;
        this.calendarService = calendarService;
        this.productions = productions;
        this.runs = runs;
        this.plan = plan;
        this.magasin = magasin;
        this.audit = audit;
        this.clock = clock;
    }

    // ---- Définitions ----

    @Transactional(readOnly = true)
    public List<Definition> definitions(long chaine) {
        return repository.findByChainIdOrderById(chaine).stream().map(EcheancesService::vue).toList();
    }

    /**
     * Remplace les échéances de l'application, validées en entier avant toute écriture (400 sinon). Verrou de la ligne
     * {@code chain} d'abord, {@code chain.version} augmentée (élément rattaché à la chaîne, CHAIN_UPDATED), audit
     * UPDATE_ECHEANCES sur {@code chain <id>}.
     */
    @Transactional
    public List<Definition> remplacer(long chaineId, List<Definition> voulues, String who) {
        Chain chaine = chaines.lockById(chaineId)
                .orElseThrow(() -> new com.homelab.app.web.ResourceNotFoundException("Application introuvable : " + chaineId));
        if (voulues == null) {
            throw new RequeteInvalide("Liste des échéances attendue");
        }
        if (voulues.size() > MAX_PAR_APPLICATION) {
            throw new RequeteInvalide(MAX_PAR_APPLICATION + " échéances au plus par application");
        }
        Map<String, Calendar> parNom = new HashMap<>();
        calendriers.findByEnvironment_IdOrderByName(chaine.getEnvironmentId()).forEach(c -> parNom.put(c.getName(), c));
        List<EcheanceApplication> nouvelles = new ArrayList<>();
        for (int i = 0; i < voulues.size(); i++) {
            nouvelles.add(valider(chaineId, voulues.get(i), i, parNom));
        }
        repository.deleteByChainId(chaineId);
        repository.flush();
        List<EcheanceApplication> enregistrees = repository.saveAll(nouvelles);
        chaines.bumpVersion(chaineId);
        audit.record("UPDATE_ECHEANCES", "chain " + chaineId, who, enregistrees.size() + " échéance(s)",
                new AuditService.Contexte(chaine.getEnvironmentCode(), chaineId));
        return enregistrees.stream().map(EcheancesService::vue).toList();
    }

    private static EcheanceApplication valider(long chaineId, Definition d, int i, Map<String, Calendar> calendriers) {
        String ou = "échéance " + (i + 1) + " : ";
        if (d == null) {
            throw new RequeteInvalide(ou + "vide");
        }
        String libelle = d.libelle() == null ? "" : d.libelle().strip();
        if (libelle.isEmpty() || libelle.length() > 120) {
            throw new RequeteInvalide(ou + "libellé obligatoire, 120 caractères au plus");
        }
        EcheanceApplication.Type type;
        try {
            type = EcheanceApplication.Type.valueOf(String.valueOf(d.type()));
        } catch (IllegalArgumentException e) {
            throw new RequeteInvalide(ou + "type HEURE ou CYCLE attendu");
        }
        Calendar calendrier = null;
        if (d.calendrier() != null && !d.calendrier().isBlank()) {
            calendrier = calendriers.get(d.calendrier());
            if (calendrier == null) {
                throw new RequeteInvalide(ou + "calendrier inconnu dans l'environnement de l'application : " + d.calendrier());
            }
        }
        if (type == EcheanceApplication.Type.HEURE) {
            if (d.heure() == null || !d.heure().matches("\\d\\d:\\d\\d")) {
                throw new RequeteInvalide(ou + "heure HH:mm obligatoire");
            }
            try {
                LocalTime.parse(d.heure());
            } catch (DateTimeParseException e) {
                throw new RequeteInvalide(ou + "heure invalide : " + d.heure());
            }
            int decalage = d.decalageJours() == null ? 0 : d.decalageJours();
            if (decalage < 0 || decalage > 7) {
                throw new RequeteInvalide(ou + "décalage de 0 à 7 jours");
            }
            return new EcheanceApplication(chaineId, libelle, type, d.heure(), decalage, null, calendrier);
        }
        if (d.dureeMaxMs() == null || d.dureeMaxMs() <= 0) {
            throw new RequeteInvalide(ou + "dureeMaxMs positive obligatoire pour CYCLE");
        }
        return new EcheanceApplication(chaineId, libelle, type, null, 0, d.dureeMaxMs(), calendrier);
    }

    private static Definition vue(EcheanceApplication e) {
        return new Definition(e.getId(), e.getLibelle(), e.getType().name(), e.getHeure(),
                e.getType() == EcheanceApplication.Type.HEURE ? e.getDecalageJours() : null, e.getDureeMaxMs(),
                e.getCalendrier() == null ? null : e.getCalendrier().getName());
    }

    // ---- État du jour ----

    /** États des échéances du jour, menacées d'abord puis par heure limite. */
    @Transactional(readOnly = true)
    public Reponse etats(LocalDate date, Long environmentId, Predicate<Chain> lisible) {
        Map<Long, Chain> portee = new HashMap<>();
        for (Chain c : chaines.findAll()) {
            if ((environmentId == null || environmentId.equals(c.getEnvironmentId())) && lisible.test(c)) {
                portee.put(c.getId(), c);
            }
        }
        List<Etat> etats = etats(date, portee);
        return new Reponse(clock.now(), etats);
    }

    /** États des échéances de ces applications pour la date (impact ECHEANCE des incidents, voies du plan). */
    @Transactional(readOnly = true)
    public List<Etat> etats(LocalDate date, Map<Long, Chain> portee) {
        if (portee.isEmpty()) {
            return List.of();
        }
        Map<Long, List<EcheanceApplication>> parChaine = repository.findByChainIdInOrderById(portee.keySet()).stream()
                .collect(Collectors.groupingBy(EcheanceApplication::getChainId));
        List<Etat> etats = new ArrayList<>();
        Instant maintenant = clock.now();
        for (var e : parChaine.entrySet()) {
            Chain c = portee.get(e.getKey());
            Prod prod = null;
            boolean lue = false;
            for (EcheanceApplication ech : e.getValue()) {
                if (ech.getCalendrier() != null && !calendarService.isOpen(ech.getCalendrier(), date)) {
                    continue;
                }
                if (!lue) {
                    prod = production(c.getId(), date);
                    lue = true;
                }
                Etat etat = etat(ech, c, date, prod, maintenant);
                if (etat != null) {
                    etats.add(etat);
                }
            }
        }
        etats.sort(Comparator.comparing((Etat x) -> !x.menacee()).thenComparing(Etat::limite));
        return etats;
    }

    private Etat etat(EcheanceApplication ech, Chain c, LocalDate date, Prod prod, Instant maintenant) {
        PlanJourneeService.Graphe graphe = plan.graphe(c.getId());
        long habituelleS = plan.cheminCritique(graphe, (etape, job) -> plan.dureePrevue(job));
        Instant debutPrevu = plan.premierCreneau(c.getId(), date);
        Instant debut = prod != null && prod.debut() != null ? prod.debut() : debutPrevu;
        Instant limite;
        if (ech.getType() == EcheanceApplication.Type.HEURE) {
            limite = date.plusDays(ech.getDecalageJours()).atTime(LocalTime.parse(ech.getHeure())).atZone(clock.zone()).toInstant();
        } else {
            if (debut == null) {
                return null; // ni production ni créneau ce jour : pas d'occurrence à surveiller
            }
            limite = debut.plusMillis(ech.getDureeMaxMs());
        }

        Instant finReelle = null;
        Instant finEstimee = null;
        String hypothese = null;
        double avancement = 0;
        String etat;
        if (prod != null && prod.statut() == ProductionStatus.DONE_OK) {
            finReelle = prod.fin();
            avancement = 1;
            etat = finReelle != null && finReelle.isAfter(limite) ? "MANQUEE" : "TENUE";
        } else if (prod != null && prod.statut() == ProductionStatus.SKIPPED) {
            return null; // sautée (lien non satisfait) : aucune exécution attendue ce jour
        } else {
            boolean bloquee = prod != null && (prod.statut() == ProductionStatus.DONE_KO || prod.statut() == ProductionStatus.ABORTED
                    || prod.statutParEtape().values().stream().anyMatch(s -> s == RunStatus.DONE_KO || s == RunStatus.ABORTED));
            if (bloquee) {
                hypothese = "REPRISE_MAINTENANT";
            }
            Instant depart = prod == null && debutPrevu != null && debutPrevu.isAfter(maintenant) ? debutPrevu : maintenant;
            long restantS = plan.cheminCritique(graphe, (etape, job) -> restant(prod, etape, job, maintenant));
            finEstimee = depart.plusSeconds(restantS);
            avancement = avancement(graphe, prod);
            if (maintenant.isAfter(limite)) {
                etat = "MANQUEE";
            } else if (prod == null || prod.statut() == ProductionStatus.PENDING && prod.debut() == null) {
                etat = finEstimee.isAfter(limite) ? "MENACEE" : "A_VENIR";
            } else {
                etat = finEstimee.isAfter(limite) ? "MENACEE" : "EN_COURS";
            }
        }
        Instant fin = finReelle != null ? finReelle : finEstimee;
        Long marge = fin == null ? null : Duration.between(fin, limite).toMillis();
        return new Etat(ech.getId(), c.getId(), c.getName(), ech.getLibelle(), ech.getType().name(), debut, limite, finEstimee,
                finReelle, marge, avancement, hypothese, etat);
    }

    /** Durée restante d'une étape (s) : 0 si terminée sans échec, durée prévue moins le temps passé si en cours. */
    private long restant(Prod prod, long etape, long job, Instant maintenant) {
        long prevue = plan.dureePrevue(job);
        RunStatus s = prod == null ? null : prod.statutParEtape().get(etape);
        if (s == RunStatus.DONE_OK || s == RunStatus.SKIPPED) {
            return 0;
        }
        if (s == RunStatus.RUNNING) {
            Instant debut = prod.debutParEtape().get(etape);
            return debut == null ? prevue : Math.max(0, prevue - Duration.between(debut, maintenant).toSeconds());
        }
        return prevue; // à faire, ou à refaire après une reprise
    }

    /** Part des étapes terminées, pondérée par leur durée habituelle (à défaut, en nombre d'étapes). */
    private double avancement(PlanJourneeService.Graphe g, Prod prod) {
        if (prod == null || g.jobDeLEtape().isEmpty()) {
            return 0;
        }
        long total = 0;
        long fait = 0;
        int faites = 0;
        for (var e : g.jobDeLEtape().entrySet()) {
            long d = plan.dureePrevue(e.getValue());
            total += d;
            RunStatus s = prod.statutParEtape().get(e.getKey());
            if (s == RunStatus.DONE_OK || s == RunStatus.SKIPPED) {
                fait += d;
                faites++;
            }
        }
        return total > 0 ? (double) fait / total : (double) faites / g.jobDeLEtape().size();
    }

    /** Dernière occurrence de la production de la date : magasin d'abord, puis tables. */
    private Prod production(long chaine, LocalDate date) {
        Optional<ProductionVue> dansLeMagasin = magasin.productions().stream()
                .filter(v -> v.chaineId() == chaine && date.equals(v.date()))
                .max(Comparator.comparingInt(ProductionVue::occurrence));
        if (dansLeMagasin.isPresent()) {
            ProductionVue v = dansLeMagasin.get();
            Map<Long, RunVue> parEtape = new HashMap<>();
            v.runs().forEach(r -> parEtape.merge(r.etapeId(), r, (a, b) -> a.id() >= b.id() ? a : b));
            Map<Long, RunStatus> statuts = new HashMap<>();
            Map<Long, Instant> debuts = new HashMap<>();
            parEtape.forEach((e, r) -> {
                statuts.put(e, r.statut());
                if (r.debut() != null) {
                    debuts.put(e, r.debut());
                }
            });
            return new Prod(v.statut(), v.debut(), v.fin(), statuts, debuts);
        }
        Optional<Production> p = productions.findByChainIdAndDateProduction(chaine, date);
        if (p.isEmpty()) {
            return null;
        }
        Map<Long, Run> parEtape = new HashMap<>();
        for (Run r : runs.findByProductionId(p.get().getId())) {
            if (r.getChainStep() != null) {
                parEtape.merge(r.getChainStep().getId(), r, (a, b) -> a.getId() >= b.getId() ? a : b);
            }
        }
        Map<Long, RunStatus> statuts = new HashMap<>();
        Map<Long, Instant> debuts = new HashMap<>();
        parEtape.forEach((e, r) -> {
            statuts.put(e, r.getStatus());
            if (r.getStartedAt() != null) {
                debuts.put(e, r.getStartedAt());
            }
        });
        return new Prod(p.get().getStatus(), p.get().getStartedAt(), p.get().getEndedAt(), statuts, debuts);
    }
}
