package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.lecture.LecteurExecutions;
import com.homelab.app.execution.lecture.ProductionVue;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.DependanceLegere;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * File « À traiter » de l'écran Exploitation (#265, contrat jordo-ui {@code docs/api/exploitation.openapi.yaml}). Un incident est
 * le dernier run d'une étape qui demande une décision humaine :
 * <ul>
 *     <li>{@code DONE_KO} (dernière tentative épuisée : un nouvel essai prévu laisse le run hors de cet état) ou {@code ABORTED} ;</li>
 *     <li>le run {@code DONE_OK} d'une étape « erreur d'application » qui a mis sa production en erreur ;</li>
 *     <li>{@code HELD}, {@code WAITING} ou {@code PENDING} dans une production active dont le créneau est dépassé de plus de
 *     {@code scheduler.exploitation.seuil-attente-ms}. Un run qui attend encore un prérequis non terminé de sa chaîne, ou dont
 *     la production attend une application amont elle-même en incident, n'est pas un incident à part : il figure dans les
 *     impacts de l'amont.</li>
 *     <li>{@code RUNNING} en dépassement de durée (#271) : démarré avant le seuil d'attente et en cours depuis plus que sa
 *     durée prévue × {@code facteur-depassement} (ou {@code duree-max-sans-reference-ms} sans durée prévue) ;
 *     {@code dureePrevueMs} est alors renseigné.</li>
 * </ul>
 * Lecture : magasin d'exécution (mode redis, lecture d'ensemble gardée {@code incidents-cache-ms}) puis archive postgres, le
 * magasin l'emportant ; en mode postgres, les tables seules. Aucune écriture, jamais de payload ni de secret (la sortie est
 * déjà masquée par les exécuteurs).
 */
@Service
public class IncidentsService {

    /** Gestes de l'écran, dans l'ordre d'affichage. */
    public enum Action { PRENDRE, RENDRE, RELANCER, LANCER, REPRENDRE, FORCER, SAUTER, RETENIR, LIBERER, ARRETER }

    public record Personne(String login, String nom) {
    }

    /** Run ou production visés ; dans le journal, un champ inconnu (purgé, supprimé) vaut {@code null}. */
    public record Reference(Long environnementId, String environnement, Long chaineId, String application, Long jobId,
                            String job, Long productionId, LocalDate dateProduction) {
    }

    /** VERSION_RECENTE : version publiée depuis moins de {@link #VERSION_RECENTE_JOURS} jours (piste pour l'opérateur). */
    public record VersionRecente(String version, Instant publieeLe, String resume) {
    }

    public record Impact(String type, boolean menace, List<String> jobs, List<String> applications, VersionRecente version,
                         EcheancesService.Etat echeance) {
    }

    static final int VERSION_RECENTE_JOURS = 7;

    public record Attente(String type, boolean satisfaite, String libelle, Long runBloquantId) {
    }

    public record GestePossible(Action action, boolean permis, String raison) {
    }

    public record Incident(long runId, RunStatus statut, Reference reference, Instant depuis, Instant creneau, Long retardMs,
                           int tentative, int tentativesMax, Integer codeSortie, String message, boolean erreurApplication,
                           Long dureePrevueMs, Personne arretePar, String consigne, Action actionConseillee,
                           PriseEnChargeService.Vue priseEnCharge,
                           List<Impact> impacts, List<Attente> attentes, List<GestePossible> gestes) {
    }

    public record Reponse(Instant miseAJour, List<Incident> incidents) {
    }

    /** Ce que l'appelant peut lire et faire : décidé par la couche web (droits), le service ne lit pas la sécurité. */
    public record Droits(Predicate<Chain> lire, Predicate<Chain> executer, String login) {
    }

    public record Filtres(Long environmentId, Long chainId, Long jobId) {
    }

    static final int MESSAGE_MAX = 300;
    private static final Set<RunStatus> TERMINE_SANS_INCIDENT = EnumSet.of(RunStatus.DONE_OK, RunStatus.SKIPPED);
    private static final Set<RunStatus> EN_ATTENTE = EnumSet.of(RunStatus.WAITING, RunStatus.PENDING, RunStatus.HELD);

    // ---- Vue commune du magasin et des tables ----

    private record R(long id, long etapeId, long jobId, JobType type, RunStatus statut, int tentative, Instant debut,
                     Instant fin, Integer code, String motif, Long retardMs, String sortie, String details) {
    }

    private record P(long id, long chaineId, LocalDate date, ProductionStatus statut, Instant creneau, boolean enErreur,
                     String messageErreur, List<R> runs) {
    }

    /** Incident brut, avant droits et filtres. */
    private record Brut(P production, R run, boolean erreurApplication, List<Long> etapesEnAval, Long dureePrevueMs) {
    }

    private final LecteurExecutions lecteur;
    private final RunRepository runs;
    private final ProductionRepository productions;
    private final ChainRepository chaines;
    private final ChainDependencyRepository dependances;
    private final ChainLinkRepository liens;
    private final JobRepository jobs;
    private final AuditLogRepository audit;
    private final com.homelab.app.repository.PriseEnChargeRepository prises;
    private final ExpectedDurationService durees;
    private final com.homelab.app.repository.ChainVersionRepository versions;
    private final EcheancesService echeances;
    private final com.homelab.app.repository.ChainStepRepository etapes;
    private final ClockService clock;
    private final SchedulerProperties.Exploitation reglages;
    private final com.homelab.app.execution.lecture.InstantaneMagasin instantane;

    public IncidentsService(LecteurExecutions lecteur, RunRepository runs, ProductionRepository productions,
                            ChainRepository chaines, ChainDependencyRepository dependances, ChainLinkRepository liens,
                            JobRepository jobs, AuditLogRepository audit,
                            com.homelab.app.repository.PriseEnChargeRepository prises, ExpectedDurationService durees,
                            ClockService clock, SchedulerProperties proprietes,
                            com.homelab.app.execution.lecture.InstantaneMagasin instantane,
                            com.homelab.app.repository.ChainVersionRepository versions, EcheancesService echeances,
                            com.homelab.app.repository.ChainStepRepository etapes) {
        this.etapes = etapes;
        this.echeances = echeances;
        this.versions = versions;
        this.instantane = instantane;
        this.durees = durees;
        this.prises = prises;
        this.lecteur = lecteur;
        this.runs = runs;
        this.productions = productions;
        this.chaines = chaines;
        this.dependances = dependances;
        this.liens = liens;
        this.jobs = jobs;
        this.audit = audit;
        this.clock = clock;
        this.reglages = proprietes.getExploitation();
    }

    @Transactional(readOnly = true)
    public Reponse lister(Droits droits, Filtres filtres) {
        Instant maintenant = clock.now();
        Instant limite = maintenant.minusMillis(reglages.getSeuilAttenteMs());
        List<P> candidates = candidates(limite);

        Map<Long, Chain> parChaine = new HashMap<>();
        chaines.findAllById(candidates.stream().map(P::chaineId).collect(Collectors.toSet()))
                .forEach(c -> parChaine.put(c.getId(), c));
        // droits et filtres de portée avant tout calcul : on ne calcule que ce que l'appelant verra
        candidates = candidates.stream().filter(p -> {
            Chain c = parChaine.get(p.chaineId());
            return c != null && droits.lire().test(c)
                    && (filtres.environmentId() == null || filtres.environmentId().equals(c.getEnvironmentId()))
                    && (filtres.chainId() == null || filtres.chainId() == p.chaineId());
        }).toList();

        Map<Long, Map<Long, List<Long>>> prerequisParChaine = prerequis(parChaine.keySet());
        List<Brut> bruts = new ArrayList<>();
        Map<Long, Optional<Long>> prevues = new HashMap<>(); // durée prévue (s) par job, lue une fois
        Set<String> enIncident = new HashSet<>(); // chaîne:date des productions qui ont un incident d'échec ou de dépassement
        for (P p : candidates) {
            Map<Long, List<Long>> pre = prerequisParChaine.getOrDefault(p.chaineId(), Map.of());
            for (R r : derniersRuns(p)) {
                boolean erreurApp = r.type() == JobType.ERREUR_APPLICATION && r.statut() == RunStatus.DONE_OK && p.enErreur();
                if (r.statut() == RunStatus.DONE_KO || r.statut() == RunStatus.ABORTED || erreurApp) {
                    bruts.add(new Brut(p, r, erreurApp, enAval(r.etapeId(), pre), null));
                    enIncident.add(p.chaineId() + ":" + p.date());
                } else if (r.statut() == RunStatus.RUNNING && r.debut() != null && r.debut().isBefore(limite)) {
                    Long prevue = depassement(r, maintenant, prevues);
                    if (prevue != null) {
                        bruts.add(new Brut(p, r, false, enAval(r.etapeId(), pre), prevue));
                        enIncident.add(p.chaineId() + ":" + p.date());
                    }
                }
            }
        }
        Map<Long, List<ChainLink>> amonts = new HashMap<>();
        liens.findByToChainIdIn(parChaine.keySet()).forEach(l -> amonts.computeIfAbsent(l.getToChainId(),
                k -> new ArrayList<>()).add(l));
        for (P p : candidates) {
            if ((p.statut() != ProductionStatus.PENDING && p.statut() != ProductionStatus.RUNNING) || p.creneau() == null
                    || !p.creneau().isBefore(limite)) {
                continue;
            }
            boolean amontEnIncident = amonts.getOrDefault(p.chaineId(), List.of()).stream()
                    .anyMatch(l -> enIncident.contains(l.getFromChainId() + ":" + p.date()));
            Map<Long, List<Long>> pre = prerequisParChaine.getOrDefault(p.chaineId(), Map.of());
            Map<Long, R> parEtape = new HashMap<>();
            derniersRuns(p).forEach(r -> parEtape.put(r.etapeId(), r));
            for (R r : parEtape.values()) {
                if (!EN_ATTENTE.contains(r.statut())) {
                    continue;
                }
                boolean prerequisTermines = pre.getOrDefault(r.etapeId(), List.of()).stream()
                        .map(parEtape::get).allMatch(x -> x == null || TERMINE_SANS_INCIDENT.contains(x.statut()));
                if (r.statut() == RunStatus.HELD || (prerequisTermines && !amontEnIncident)) {
                    bruts.add(new Brut(p, r, false, enAval(r.etapeId(), pre), null));
                }
            }
        }

        Map<Long, Job> parJob = new HashMap<>();
        Set<Long> idsJobs = new HashSet<>();
        bruts.forEach(b -> {
            idsJobs.add(b.run().jobId());
            b.etapesEnAval().forEach(e -> b.production().runs().stream().filter(r -> r.etapeId() == e)
                    .forEach(r -> idsJobs.add(r.jobId())));
        });
        jobs.findAllById(idsJobs).forEach(j -> parJob.put(j.getId(), j));
        if (filtres.jobId() != null) {
            bruts = bruts.stream().filter(b -> filtres.jobId() == b.run().jobId()).toList();
        }
        bruts = bruts.stream()
                .sorted(Comparator.comparing((Brut b) -> depuis(b), Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparingLong(b -> b.run().id()))
                .limit(reglages.getIncidentsMax()).toList();

        Map<String, String> arretes = arretesPar(bruts);
        Map<Long, PriseEnChargeService.Vue> prisesParRun = new HashMap<>();
        prises.findAllById(bruts.stream().map(b -> b.run().id()).toList())
                .forEach(p -> prisesParRun.put(p.getRunId(), PriseEnChargeService.Vue.de(p)));
        Map<Long, List<String>> applicationsEnAval = new HashMap<>();
        Map<Long, VersionRecente> recentes = versionsRecentes(bruts.stream().map(b -> b.production().chaineId())
                .collect(Collectors.toSet()), maintenant);
        Map<String, List<EcheancesService.Etat>> echeancesDuJour = new HashMap<>();
        Map<Long, com.homelab.app.domain.ChainStep> parEtape = new HashMap<>();
        etapes.findAllById(bruts.stream().map(b -> b.run().etapeId()).filter(id -> id > 0).collect(Collectors.toSet()))
                .forEach(e -> parEtape.put(e.getId(), e));
        List<Incident> incidents = new ArrayList<>();
        for (Brut b : bruts) {
            Chain c = parChaine.get(b.production().chaineId());
            List<EcheancesService.Etat> ech = echeancesDuJour.computeIfAbsent(c.getId() + ":" + b.production().date(),
                    k -> this.echeances.etats(b.production().date(), Map.of(c.getId(), c)));
            incidents.add(incident(b, c, parJob, arretes, amonts.getOrDefault(c.getId(), List.of()),
                    applicationsEnAval.computeIfAbsent(c.getId(), this::applicationsEnAval), droits.executer().test(c),
                    prisesParRun.get(b.run().id()), droits.login(), recentes.get(c.getId()), ech,
                    parEtape.get(b.run().etapeId())));
        }
        // menace d'échéance d'abord, puis ancienneté (ordre déjà établi)
        incidents.sort(Comparator.comparing((Incident i) -> i.impacts().stream().noneMatch(Impact::menace)));
        return new Reponse(maintenant, incidents);
    }

    /**
     * Dépassement de durée d'un run RUNNING : écoulé au-delà de la durée prévue × {@code facteur-depassement} ; sans durée
     * prévue (trop peu d'exécutions), au-delà de {@code duree-max-sans-reference-ms} (0 = jamais). Renvoie la durée prévue en
     * millisecondes (0 sans référence), ou {@code null} si le run ne dépasse pas.
     */
    private Long depassement(R r, Instant maintenant, Map<Long, Optional<Long>> prevues) {
        long ecouleMs = java.time.Duration.between(r.debut(), maintenant).toMillis();
        Optional<Long> prevue = prevues.computeIfAbsent(r.jobId(), durees::expectedSeconds);
        if (prevue.isPresent() && prevue.get() > 0) {
            long prevueMs = prevue.get() * 1000L;
            return ecouleMs > prevueMs * reglages.getFacteurDepassement() ? prevueMs : null;
        }
        long max = reglages.getDureeMaxSansReferenceMs();
        return max > 0 && ecouleMs > max ? 0L : null;
    }

    /** Dernière version publiée de chaque chaîne dans les {@link #VERSION_RECENTE_JOURS} derniers jours. */
    private Map<Long, VersionRecente> versionsRecentes(Set<Long> idsChaines, Instant maintenant) {
        Map<Long, VersionRecente> m = new HashMap<>();
        if (!idsChaines.isEmpty()) {
            for (Object[] l : versions.publieesEntre(maintenant.minus(java.time.Duration.ofDays(VERSION_RECENTE_JOURS)),
                    maintenant.plusSeconds(1), idsChaines)) {
                m.put(((Number) l[0]).longValue(), new VersionRecente("V" + l[1], (Instant) l[2], (String) l[3]));
            }
        }
        return m;
    }

    /** Vrai si le run est aujourd'hui un incident de la file (sans filtre de droits). */
    @Transactional(readOnly = true)
    public boolean estIncident(long runId, Chain chaine) {
        return lister(new Droits(c -> true, c -> true, null), new Filtres(null, chaine.getId(), null)).incidents().stream()
                .anyMatch(i -> i.runId() == runId);
    }

    // ---- Lecture ----

    private List<P> candidates(Instant limite) {
        List<P> resultat = new ArrayList<>();
        Set<Long> masquees = new HashSet<>();
        if (lecteur.actif()) {
            for (P p : magasin()) {
                masquees.add(p.id());
                resultat.add(p);
            }
        }
        Set<Long> ids = new TreeSet<>(runs.productionsAvecEchec());
        ids.addAll(productions.enErreurApplication());
        ids.addAll(runs.productionsEnRetard(limite));
        ids.addAll(runs.productionsAvecRunDepuis(limite));
        ids.removeAll(masquees);
        if (!ids.isEmpty()) {
            Map<Long, List<Run>> parProduction = new HashMap<>();
            for (Run r : runs.findByProductionIdIn(ids)) {
                parProduction.computeIfAbsent(r.getProduction().getId(), k -> new ArrayList<>()).add(r);
            }
            parProduction.values().forEach(l -> resultat.add(depuisTables(l)));
        }
        return resultat;
    }

    /** Productions du magasin (lecture d'ensemble partagée avec le plan et l'historique). */
    private List<P> magasin() {
        return instantane.productions().stream().map(IncidentsService::depuisMagasin).toList();
    }

    private static P depuisMagasin(ProductionVue v) {
        return new P(v.id(), v.chaineId(), v.date(), v.statut(), v.prevueLe(), v.enErreur(), v.messageErreur(),
                v.runs().stream().map(r -> new R(r.id(), r.etapeId(), r.jobId(), r.type(), r.statut(), r.tentative(), r.debut(),
                        r.fin(), r.code(), r.motif(), r.retardMs(), r.sortie(), r.details())).toList());
    }

    private static P depuisTables(List<Run> l) {
        Production p = l.get(0).getProduction();
        return new P(p.getId(), p.getChain().getId(), p.getDateProduction(), p.getStatus(), p.getScheduledAt(), p.isEnErreur(),
                p.getMessageErreur(), l.stream().map(r -> new R(r.getId(),
                        r.getChainStep() == null ? -r.getId() : r.getChainStep().getId(), r.getJob().getId(),
                        r.getJob().getType(), r.getStatus(), r.getAttempt() == null ? 0 : r.getAttempt(), r.getStartedAt(),
                        r.getEndedAt(), r.getExitCode(), r.getMotifAttente(), r.getRetardMs(), r.getOutputRef(), r.getDetails()))
                .toList());
    }

    /** Dernier run de chaque étape (une relance en mode postgres crée un nouveau run pour la même étape). */
    private static List<R> derniersRuns(P p) {
        Map<Long, R> parEtape = new HashMap<>();
        for (R r : p.runs()) {
            parEtape.merge(r.etapeId(), r, (a, b) -> a.id() >= b.id() ? a : b);
        }
        return parEtape.values().stream().sorted(Comparator.comparingLong(R::id)).toList();
    }

    /** Prérequis de chaque étape (prérequis retirés exclus), par chaîne. */
    private Map<Long, Map<Long, List<Long>>> prerequis(Set<Long> idsChaines) {
        Map<Long, Map<Long, List<Long>>> m = new HashMap<>();
        if (idsChaines.isEmpty()) {
            return m;
        }
        for (DependanceLegere d : dependances.dependancesLegeresDesChaines(idsChaines)) {
            if (!d.prerequisRetire()) {
                m.computeIfAbsent(d.chaineId(), k -> new HashMap<>()).computeIfAbsent(d.etapeId(), k -> new ArrayList<>())
                        .add(d.prerequisId());
            }
        }
        return m;
    }

    /** Étapes en aval (transitivement) d'une étape. */
    private static List<Long> enAval(long etape, Map<Long, List<Long>> prerequis) {
        Map<Long, List<Long>> successeurs = new HashMap<>();
        prerequis.forEach((e, pres) -> pres.forEach(pr -> successeurs.computeIfAbsent(pr, k -> new ArrayList<>()).add(e)));
        Set<Long> vus = new LinkedHashSet<>();
        ArrayDeque<Long> file = new ArrayDeque<>(successeurs.getOrDefault(etape, List.of()));
        while (!file.isEmpty()) {
            Long e = file.poll();
            if (vus.add(e)) {
                file.addAll(successeurs.getOrDefault(e, List.of()));
            }
        }
        return List.copyOf(vus);
    }

    /** Applications en aval par les liens entre applications (transitivement), triées par nom. */
    private List<String> applicationsEnAval(long chaine) {
        Set<Long> vues = new HashSet<>(Set.of(chaine));
        Set<Long> front = Set.of(chaine);
        while (!front.isEmpty()) {
            Set<Long> suivant = new HashSet<>();
            for (ChainLink l : liens.findByFromChainIdIn(front)) {
                if (vues.add(l.getToChainId())) {
                    suivant.add(l.getToChainId());
                }
            }
            front = suivant;
        }
        vues.remove(chaine);
        if (vues.isEmpty()) {
            return List.of();
        }
        Set<String> noms = new TreeSet<>();
        chaines.findAllById(vues).forEach(c -> noms.add(c.getName()));
        return List.copyOf(noms);
    }

    /** Auteur de l'arrêt des runs ABORTED (audit ABORT_RUN sur le run, ou ABORT_PRODUCTION sur sa production). */
    private Map<String, String> arretesPar(List<Brut> bruts) {
        Set<String> cibles = new HashSet<>();
        bruts.stream().filter(b -> b.run().statut() == RunStatus.ABORTED).forEach(b -> {
            cibles.add("run " + b.run().id());
            cibles.add("production " + b.production().id());
        });
        Map<String, String> m = new HashMap<>();
        if (!cibles.isEmpty()) {
            audit.auteurs(List.of("ABORT_RUN", "ABORT_PRODUCTION"), cibles).forEach(l -> m.put((String) l[0], (String) l[1]));
        }
        return m;
    }

    // ---- Construction ----

    private static Instant depuis(Brut b) {
        R r = b.run();
        if (EN_ATTENTE.contains(r.statut())) {
            return b.production().creneau();
        }
        return r.fin() != null ? r.fin() : r.debut() != null ? r.debut() : b.production().creneau();
    }

    private Incident incident(Brut b, Chain c, Map<Long, Job> parJob, Map<String, String> arretes, List<ChainLink> amonts,
                              List<String> applicationsEnAval, boolean peutExecuter, PriseEnChargeService.Vue prise,
                              String login, VersionRecente recente, List<EcheancesService.Etat> echeances,
                              com.homelab.app.domain.ChainStep etape) {
        P p = b.production();
        R r = b.run();
        Job job = parJob.get(r.jobId());
        Reference ref = new Reference(c.getEnvironmentId(), c.getEnvironmentCode(), c.getId(), c.getName(), r.jobId(),
                job == null ? null : job.getName(), p.id(), p.date());
        int max = job == null || job.getRetryCount() == null ? 1 : job.getRetryCount() + 1;

        List<Impact> impacts = new ArrayList<>();
        // échéances de l'application à la date de la production qui ne sont pas encore tenues (#268)
        boolean menace = echeances.stream().anyMatch(EcheancesService.Etat::menacee);
        for (EcheancesService.Etat e : echeances) {
            if (!"TENUE".equals(e.etat())) {
                impacts.add(new Impact("ECHEANCE", e.menacee(), null, null, null, e));
            }
        }
        Map<Long, R> parEtape = new HashMap<>();
        derniersRuns(p).forEach(x -> parEtape.put(x.etapeId(), x));
        List<String> bloques = b.etapesEnAval().stream().map(parEtape::get)
                .filter(x -> x != null && x.statut() != RunStatus.DONE_OK)
                .map(x -> parJob.containsKey(x.jobId()) ? parJob.get(x.jobId()).getName() : null)
                .filter(n -> n != null).distinct().sorted().toList();
        if (!bloques.isEmpty()) {
            impacts.add(new Impact("BLOQUE_JOBS", menace, bloques, null, null, null));
        }
        if (!applicationsEnAval.isEmpty()) {
            impacts.add(new Impact("BLOQUE_APPLICATIONS", menace, null, applicationsEnAval, null, null));
        }
        if (recente != null) {
            impacts.add(new Impact("VERSION_RECENTE", false, null, null, recente, null));
        }

        Personne arretePar = null;
        if (r.statut() == RunStatus.ABORTED) {
            String who = arretes.getOrDefault("run " + r.id(), arretes.get("production " + p.id()));
            arretePar = who == null ? null : new Personne(who, who);
        }
        String message = b.erreurApplication() ? p.messageErreur() : message(r);
        // geste saisi en conception (#274), sinon défaut de l'écran
        Action conseillee = etape != null && etape.getActionConseillee() != null
                ? Action.valueOf(etape.getActionConseillee())
                : r.statut() == RunStatus.DONE_KO || b.erreurApplication() ? Action.REPRENDRE
                : r.statut() == RunStatus.ABORTED ? Action.RELANCER : null;
        return new Incident(r.id(), r.statut(), ref, depuis(b), p.creneau(), r.retardMs(), r.tentative(), max, r.code(),
                message, b.erreurApplication(), b.dureePrevueMs(), arretePar, etape == null ? null : etape.getConsigne(),
                conseillee, prise, impacts,
                attentes(p, r, amonts),
                gestes(p, r, c, peutExecuter, prise, login));
    }

    /** Dernière ligne non vide de la sortie, à défaut le dernier segment des détails ; bornée à 300 caractères. */
    static String message(R r) {
        String texte = derniereLigne(r.sortie());
        if (texte == null && r.details() != null) {
            String[] segments = r.details().split(" \\| ");
            texte = derniereLigne(segments[segments.length - 1]);
        }
        if (texte == null) {
            return null;
        }
        return texte.length() <= MESSAGE_MAX ? texte : texte.substring(texte.length() - MESSAGE_MAX);
    }

    private static String derniereLigne(String s) {
        if (s == null) {
            return null;
        }
        String[] lignes = s.split("\\R");
        for (int i = lignes.length - 1; i >= 0; i--) {
            if (!lignes[i].isBlank()) {
                return lignes[i].strip();
            }
        }
        return null;
    }

    private List<Attente> attentes(P p, R r, List<ChainLink> amonts) {
        if (!EN_ATTENTE.contains(r.statut())) {
            return List.of();
        }
        List<Attente> a = new ArrayList<>();
        if (r.statut() == RunStatus.HELD) {
            a.add(new Attente("RETENU", false, "Retenu par un opérateur : à libérer pour qu'il parte.", null));
        }
        if (p.statut() == ProductionStatus.PENDING) {
            for (ChainLink l : amonts) {
                a.add(attenteDeLien(l, p.date()));
            }
        }
        if (r.motif() != null && !r.motif().isBlank()) {
            String motif = r.motif().strip();
            String type = r.type() == JobType.AGENT ? "AGENT" : "RESSOURCE";
            a.add(new Attente(type, false, Character.toUpperCase(motif.charAt(0)) + motif.substring(1) + ".", null));
        } else if (r.type() == JobType.AGENT && r.statut() == RunStatus.PENDING) {
            a.add(new Attente("AGENT", false, "En attente de remise à l'agent.", null));
        }
        return a;
    }

    private Attente attenteDeLien(ChainLink l, LocalDate date) {
        Chain amont = chaines.findById(l.getFromChainId()).orElse(null);
        if (amont == null) {
            return new Attente("LIEN", false, "Attend une application supprimée.", null);
        }
        String attendu = switch (l.getCondition() == null ? DependencyCondition.ON_SUCCESS : l.getCondition()) {
            case ON_SUCCESS -> "terminée OK";
            case ON_FAILURE -> "terminée en échec";
            case ALWAYS -> "terminée";
        };
        String base = "Attend " + amont.getName() + " du " + date + " " + attendu + ".";
        ProductionStatus st = productionDe(amont.getId(), date);
        if (st == null) {
            return new Attente("LIEN", false, base + " Elle n'a pas encore de production.", null);
        }
        boolean finie = st == ProductionStatus.DONE_OK || st == ProductionStatus.DONE_KO || st == ProductionStatus.ABORTED
                || st == ProductionStatus.SKIPPED;
        boolean satisfaite = finie && switch (l.getCondition() == null ? DependencyCondition.ON_SUCCESS : l.getCondition()) {
            case ON_SUCCESS -> st == ProductionStatus.DONE_OK;
            case ON_FAILURE -> st == ProductionStatus.DONE_KO || st == ProductionStatus.ABORTED;
            case ALWAYS -> true;
        };
        return new Attente("LIEN", satisfaite, base + " Elle est " + libelle(st) + ".", null);
    }

    private ProductionStatus productionDe(long chaine, LocalDate date) {
        if (lecteur.actif()) {
            ProductionStatus st = magasin().stream().filter(v -> v.chaineId() == chaine && v.date().equals(date))
                    .max(Comparator.comparingLong(P::id)).map(P::statut).orElse(null);
            if (st != null) {
                return st;
            }
        }
        return productions.findByChainIdAndDateProduction(chaine, date).map(Production::getStatus).orElse(null);
    }

    private static String libelle(ProductionStatus st) {
        return switch (st) {
            case PENDING -> "en attente";
            case RUNNING -> "en cours";
            case DONE_OK -> "terminée OK";
            case DONE_KO -> "en échec";
            case ABORTED -> "arrêtée";
            case SKIPPED -> "sautée";
        };
    }

    /** Tous les gestes, chacun permis ou non avec sa raison (le front n'en recalcule aucun). */
    private static List<GestePossible> gestes(P p, R r, Chain c, boolean peutExecuter, PriseEnChargeService.Vue prise,
                                              String login) {
        String droit = peutExecuter ? null : "Droit PRODUCTION:EXECUTE manquant sur " + c.getName();
        RunStatus s = r.statut();
        boolean fermee = p.statut() == ProductionStatus.DONE_KO || p.statut() == ProductionStatus.ABORTED;
        boolean unRunTourne = p.runs().stream().anyMatch(x -> x.statut() == RunStatus.RUNNING);
        List<GestePossible> g = new ArrayList<>();
        boolean aMoi = prise != null && prise.par().login().equals(login);
        // PRENDRE reste permis si un autre l'a : le front propose alors de reprendre la main (forcer)
        g.add(geste(Action.PRENDRE, droit, !aMoi, "Vous avez déjà pris cet incident en charge"));
        g.add(geste(Action.RENDRE, droit, aMoi, prise == null ? "Personne n'a pris cet incident en charge"
                : "Pris en charge par " + prise.par().nom()));
        g.add(geste(Action.RELANCER, droit, s != RunStatus.RUNNING, "Le run est en cours d'exécution"));
        boolean evalueParLeMoteur = r.type() == JobType.GATE || r.type() == JobType.ERREUR_APPLICATION;
        g.add(geste(Action.LANCER, droit, s == RunStatus.WAITING && !evalueParLeMoteur, evalueParLeMoteur
                ? "Une porte ou une erreur d'application est évaluée par le moteur"
                : s == RunStatus.PENDING ? "Le run est déjà prêt : il attend une place d'exécution, une ressource ou son agent"
                : "Seul un run en attente se lance sans attendre"));
        g.add(geste(Action.REPRENDRE, droit, fermee && !unRunTourne,
                unRunTourne ? "Un run de la production est en cours" : "La production n'est ni en échec ni arrêtée"));
        g.add(geste(Action.FORCER, droit, s == RunStatus.DONE_KO || s == RunStatus.ABORTED,
                "Seul un run en échec ou arrêté se force à OK"));
        g.add(geste(Action.SAUTER, droit, EN_ATTENTE.contains(s), "Seul un run en attente ou retenu se saute"));
        g.add(geste(Action.RETENIR, droit, s == RunStatus.WAITING || s == RunStatus.PENDING, "Seul un run en attente se retient"));
        g.add(geste(Action.LIBERER, droit, s == RunStatus.HELD, "Le run n'est pas retenu"));
        g.add(geste(Action.ARRETER, droit, EN_ATTENTE.contains(s) || s == RunStatus.RUNNING, "Le run est déjà terminé"));
        return g;
    }

    private static GestePossible geste(Action a, String droit, boolean etatPermet, String raisonEtat) {
        if (droit != null) {
            return new GestePossible(a, false, droit);
        }
        return new GestePossible(a, etatPermet, etatPermet ? null : raisonEtat);
    }
}
