package com.homelab.app.scheduler.run;

import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Machine à états des runs pour les productions actives :
 * WAITING (dépendances) -> PENDING (prêt) -> RUNNING -> DONE_OK / DONE_KO / SKIPPED.
 */
@Service
public class RunScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunScheduler.class);

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final Map<JobType, RunExecutor> executors;

    public RunScheduler(ProductionRepository productionRepository, RunRepository runRepository,
                        ChainDependencyRepository dependencyRepository, List<RunExecutor> executorList,
                        com.homelab.app.scheduler.SchedulerMetrics metrics,
                        com.homelab.app.scheduler.AlertService alerts,
                        com.homelab.app.scheduler.run.RunStateService runState,
                        com.homelab.app.scheduler.ClockService clock,
                        com.homelab.app.scheduler.SchedulerProperties properties) {
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.dependencyRepository = dependencyRepository;
        this.runState = runState;
        this.clock = clock;
        this.properties = properties;
        this.metrics = metrics;
        this.alerts = alerts;
        this.executors = executorList.stream()
                .collect(Collectors.toMap(RunExecutor::type, Function.identity()));
    }

    private final com.homelab.app.scheduler.run.RunStateService runState;
    private final com.homelab.app.scheduler.ClockService clock;
    private final com.homelab.app.scheduler.SchedulerProperties properties;
    private final com.homelab.app.scheduler.SchedulerMetrics metrics;
    private final com.homelab.app.scheduler.AlertService alerts;

    /**
     * Avance les productions actives d'un cran. Synchronisé (sans transaction englobante :
     * chaque transition CAS de RunStateService commite immédiatement en REQUIRES_NEW avant
     * le lancement des threads asynchrones des exécuteurs).
     */
    public synchronized void advance() {
        advance(1);
    }

    /**
     * Avancement « en chaîne » : rejoue l'avancement tant qu'au moins un run a changé d'état (au plus
     * {@code scheduler.max-passes-per-tick} passes). Un run prêt est ainsi lancé dans le même tick, et un prérequis
     * terminé débloque ses dépendants sans attendre le tick suivant. Chaque passe relit les runs en base ; les
     * transitions restent des CAS, une par run et par passe.
     *
     * @return nombre de passes effectuées (la dernière n'a rien changé, sauf si la borne est atteinte)
     */
    public synchronized int advanceEnChaine() {
        return advance(Math.max(1, properties.getMaxPassesPerTick()));
    }

    /** Places restantes pour lancer des runs K8S_JOB pendant la passe en cours (limite scheduler.k8s.max-concurrent). */
    private int placesK8s;

    /** Vrai pendant qu'un avancement tourne sur ce thread : ses propres transitions ne réveillent pas le moteur (il rejoue ses passes). */
    private static final ThreadLocal<Boolean> EN_AVANCEMENT = ThreadLocal.withInitial(() -> false);

    public static boolean enAvancement() {
        return EN_AVANCEMENT.get();
    }

    private int advance(int maxPasses) {
        boolean dejaEnAvancement = EN_AVANCEMENT.get();
        EN_AVANCEMENT.set(true);
        long debut = System.nanoTime();
        int passes = 0;
        try {
            passes = avancer(maxPasses);
            return passes;
        } finally {
            EN_AVANCEMENT.set(dejaEnAvancement);
            long ms = (System.nanoTime() - debut) / 1_000_000;
            if (ms > 2000) {
                // un avancement long retarde la détection des fins : à surveiller
                log.warn("Avancement long : {} passes en {} ms", passes, ms);
            }
        }
    }

    private int avancer(int maxPasses) {
        int passes = 0;
        while (passes < maxPasses) {
            passes++;
            boolean change = false;
            calculerPlacesK8s();
            List<Production> active = productionRepository
                    .findByStatusIn(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING));
            for (Production production : active) {
                try {
                    change |= advanceProduction(production);
                } catch (Exception e) {
                    log.error("Echec d'avancement de la production {}", production.getId(), e);
                }
            }
            if (!change) {
                break;
            }
        }
        return passes;
    }

    /** Places libres = limite - runs K8S_JOB déjà RUNNING (relus en base : valable aussi après un redémarrage ou avec 2 instances). */
    private void calculerPlacesK8s() {
        if (!executors.containsKey(JobType.K8S_JOB)) {
            placesK8s = Integer.MAX_VALUE;
            return;
        }
        long enCours = runRepository.compter(RunStatus.RUNNING, JobType.K8S_JOB);
        placesK8s = (int) Math.max(0, properties.getK8s().getMaxConcurrent() - enCours);
    }

    /** Vrai s'il existe au moins une production à faire avancer (le tick rapide ne tourne que dans ce cas). */
    public boolean hasActiveProductions() {
        return productionRepository.existsByStatusIn(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING));
    }

    /**
     * À appeler depuis une méthode {@code @Transactional} qui vient de modifier des runs : les CAS de
     * {@link RunStateService} s'exécutent en REQUIRES_NEW et ne voient pas les modifications non
     * commitées de la transaction englobante (ils ne trouvent aucune ligne et ne font rien, l'effet
     * n'arrive alors qu'au tick suivant). L'avancement est donc différé après le commit.
     * Sans transaction active, il s'exécute immédiatement.
     */
    public void advanceAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            advanceEnChaine();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    advanceEnChaine();
                } catch (Exception e) {
                    log.error("Echec de l'avancement après commit", e);
                }
            }
        });
    }

    /** @return vrai si au moins un run a changé d'état pendant cette passe */
    private boolean advanceProduction(Production production) {
        Instant now = Instant.now();
        List<Run> runs = runRepository.chargerDeLaProduction(production.getId());
        ContextePasse contexte = contexteDeLaPasse(production, runs);

        // lecture groupée de l'état des exécutions en cours (un appel par type plutôt qu'un par run)
        Map<JobType, List<Run>> enCours = runs.stream().filter(r -> r.getStatus() == RunStatus.RUNNING)
                .collect(Collectors.groupingBy(r -> r.getJob().getType()));
        enCours.forEach((type, liste) -> {
            RunExecutor executor = executors.get(type);
            if (executor != null) {
                try {
                    executor.preparerPoll(liste);
                } catch (Exception e) {
                    log.warn("Lecture groupée impossible pour le type {} (lecture run par run)", type, e);
                }
            }
        });
        boolean change = false;
        try {
            for (Run run : runs) {
                change |= processRun(run, now, contexte);
            }
        } finally {
            enCours.keySet().forEach(type -> {
                RunExecutor executor = executors.get(type);
                if (executor != null) {
                    executor.terminerPoll();
                }
            });
        }
        // statuts relus en base : dans le rappel afterCommit d'une action opérateur, le contexte de
        // persistance de la transaction close sert encore les entités Run dans leur état d'avant les CAS
        // (REQUIRES_NEW) de cet avancement
        reconcile(production, runRepository.findStatusesByProductionId(production.getId()));
        return change;
    }

    /**
     * Ce que la passe lit pour évaluer les dépendances, relu UNE fois par production et par passe : dépendances de la chaîne par
     * étape, et dernier run de chaque étape (le plus récent : une relance d'étape crée un nouveau run). Un prérequis passé à
     * l'état terminal pendant la passe est vu à la passe suivante (l'avancement en chaîne rejoue les passes).
     */
    private record ContextePasse(Map<Long, List<DependanceLegere>> dependances, Map<Long, Run> runParEtape) {
    }

    private ContextePasse contexteDeLaPasse(Production production, List<Run> runs) {
        Map<Long, List<DependanceLegere>> deps = new java.util.HashMap<>();
        if (runs.stream().anyMatch(r -> r.getStatus() == RunStatus.WAITING && r.getChainStep() != null)) {
            for (DependanceLegere d : dependencyRepository.dependancesLegeres(production.getChain().getId())) {
                deps.computeIfAbsent(d.etapeId(), k -> new java.util.ArrayList<>()).add(d);
            }
        }
        Map<Long, Run> parEtape = new java.util.HashMap<>();
        for (Run r : runs) {
            if (r.getChainStep() != null) {
                parEtape.merge(r.getChainStep().getId(), r, (a, b) -> a.getId() >= b.getId() ? a : b);
            }
        }
        return new ContextePasse(deps, parEtape);
    }

    private boolean processRun(Run run, Instant now, ContextePasse contexte) {
        switch (run.getStatus()) {
            case WAITING: {
                DependencyOutcome outcome = evaluateDependencies(run, contexte);
                if (outcome == DependencyOutcome.NOT_YET) {
                    return false;
                }
                if (outcome == DependencyOutcome.FAIL_PROPAGATE) {
                    return runState.casRun(run.getId(), RunStatus.WAITING, RunStatus.SKIPPED);
                }
                return runState.casRun(run.getId(), RunStatus.WAITING, RunStatus.PENDING);
            }
            case PENDING: {
                if (run.getNextAttemptAt() != null && now.isBefore(run.getNextAttemptAt())) {
                    return false; // retry différé
                }
                if (run.getJob().getType() == JobType.K8S_JOB && placesK8s <= 0) {
                    return false; // limite atteinte : inutile de relire le run, il reste PENDING
                }
                // garde-fou anti double-dispatch (reprend le run à la base)
                Optional<Run> fresh = runRepository.findById(run.getId());
                if (fresh.isPresent() && fresh.get().getStatus() != RunStatus.PENDING) {
                    log.info("Run {} n'est plus PENDING ({}), dispatch annulé", run.getId(), fresh.get().getStatus());
                    return false;
                }
                RunExecutor executor = executors.get(run.getJob().getType());
                if (executor == null) {
                    runState.markTerminal(run, RunStatus.DONE_KO, null, null,
                            "Aucun exécuteur disponible pour le type " + run.getJob().getType());
                    return false;
                }
                if (run.getJob().getType() == JobType.K8S_JOB) {
                    if (placesK8s <= 0) {
                        return false; // limite atteinte : le run reste PENDING, il partira dès qu'une place se libère
                    }
                    placesK8s--;
                }
                executor.dispatch(run);
                return true;
            }
            case RUNNING: {
                RunExecutor executor = executors.get(run.getJob().getType());
                if (executor != null) {
                    return executor.poll(run);
                }
                return false;
            }
            default:
                return false; // DONE_*, ABORTED, HELD, SKIPPED : rien à faire
        }
    }

    private enum DependencyOutcome {
        SATISFIED,
        NOT_YET,
        FAIL_PROPAGATE
    }

    private DependencyOutcome evaluateDependencies(Run run, ContextePasse contexte) {
        if (run.getChainStep() == null) {
            return DependencyOutcome.SATISFIED;
        }
        List<DependanceLegere> deps = contexte.dependances().getOrDefault(run.getChainStep().getId(), List.of());

        // jointure : toutes les dépendances sont évaluées (un prérequis non terminal fait attendre,
        // sinon l'étape n'est lancée que si chaque dépendance est satisfaite)
        boolean toutesSatisfaites = true;
        for (DependanceLegere dep : deps) {
            Run prerequis = contexte.runParEtape().get(dep.prerequisId());
            if (prerequis == null) {
                // un prérequis retiré n'a pas de run dans les productions créées après son retrait :
                // on l'ignore ; s'il a un run (production plus ancienne), il est attendu comme avant
                if (dep.prerequisRetire()) {
                    continue;
                }
                return DependencyOutcome.NOT_YET;
            }
            RunStatus st = prerequis.getStatus();
            if (st == RunStatus.WAITING || st == RunStatus.PENDING || st == RunStatus.RUNNING || st == RunStatus.HELD) {
                return DependencyOutcome.NOT_YET;
            }
            boolean ok = st == RunStatus.DONE_OK;
            boolean failed = st == RunStatus.DONE_KO || st == RunStatus.ABORTED || st == RunStatus.SKIPPED;

            DependencyCondition condition = dep.condition() != null ? dep.condition() : DependencyCondition.ON_SUCCESS;
            boolean satisfaite;
            switch (condition) {
                case ON_SUCCESS:
                    satisfaite = ok;
                    break;
                case ON_FAILURE:
                    satisfaite = failed;
                    break;
                case ALWAYS:
                default:
                    satisfaite = true;
            }
            toutesSatisfaites &= satisfaite;
        }
        return toutesSatisfaites ? DependencyOutcome.SATISFIED : DependencyOutcome.FAIL_PROPAGATE;
    }

    /**
     * Réévalue le statut global de la production (CAS : PENDING→RUNNING, RUNNING→terminal). Le CAS
     * terminal ne passe que si aucun run n'est redevenu actif depuis la lecture des statuts.
     */
    private void reconcile(Production production, List<RunStatus> statuts) {
        boolean allTerminal = statuts.stream()
                .allMatch(st -> st == RunStatus.DONE_OK || st == RunStatus.DONE_KO
                        || st == RunStatus.ABORTED || st == RunStatus.SKIPPED);
        Instant nowC = clock.now();
        if (allTerminal && !statuts.isEmpty()) {
            boolean ko = statuts.stream()
                    .anyMatch(st -> st == RunStatus.DONE_KO || st == RunStatus.ABORTED);
            ProductionStatus target = ko ? ProductionStatus.DONE_KO : ProductionStatus.DONE_OK;
            int rows = runState.casProduction(production.getId(), ProductionStatus.RUNNING, target, null, nowC);
            if (rows == 0) {
                rows = runState.casProduction(production.getId(), ProductionStatus.PENDING, target, nowC, nowC);
            }
            if (rows > 0) {
                log.info("Production {} terminée : {}", production.getId(), target);
                if (target == ProductionStatus.DONE_KO) {
                    metrics.productionKo();
                    alerts.productionFailed(production, target);
                }
            }
            return;
        }
        runState.casProduction(production.getId(), ProductionStatus.PENDING, ProductionStatus.RUNNING, nowC, null);
    }

    // ---- Points d'entrée des exécuteurs ----
    // (transitions gérées par RunStateService : markRunning / markTerminal / handleFailure)

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }

    // ---- Réconciliation des orphelins (test de chaos #1) ----

    /**
     * Un run RUNNING sans exécuteur vivant est un orphelin :
     *  - SHELL / HTTP / SQL_SCRIPT / SSH / SFTP : exécution in-JVM, perdue si le pod a redémarré → DONE_KO
     *    au-delà du seuil ;
     *  - K8S_JOB : le poll gère le job présent et dispose déjà de sa logique s'il a définitivement
     *    disparu : on ignore ces runs ici ;
     *  - SUB_CHAIN : aucune exécution locale, l'état est entièrement en base (production fille) et le poll
     *    le relit à chaque tick, quelle que soit la durée de la fille : on ignore ces runs aussi.
     *  - FILE_WATCH : attente reconstructible depuis le run, reprise par le poll après un redémarrage ; le poll
     *    échoue le run à son délai, donc le seuil (délai + 5 min) ne peut être franchi que si le poll ne conclut
     *    plus (type désactivé, bogue) : filet de sécurité, avec un message qui le dit.
     * L'âge est mesuré depuis le début de la tentative en cours ({@code startedAt}).
     */
    @Transactional
    public void reconcileOrphans() {
        Instant now = clock.now();
        List<Run> running = runRepository.findByStatusIn(List.of(RunStatus.RUNNING));
        for (Run run : running) {
            if (run.getStartedAt() == null) continue;
            // seuil par run : un job long (timeout élevé) n'est pas un orphelin avant son timeout + 5 min
            Integer timeout = run.getJob().getTimeoutSeconds();
            long seuilMinutes = Math.max(properties.getMaxReconciliationMinutes(),
                    (timeout == null ? 3600 : timeout) / 60 + 5L);
            java.time.Duration seuil = java.time.Duration.ofMinutes(seuilMinutes);
            java.time.Duration age = java.time.Duration.between(run.getStartedAt(), now);
            if (age.compareTo(seuil) <= 0) {
                continue;
            }
            if (run.getJob().getType() == JobType.K8S_JOB) {
                continue; // géré par le poll (job k8s vivant, avec deadline k8s)
            }
            if (run.getJob().getType() == JobType.SUB_CHAIN) {
                continue; // pas d'exécution locale : le poll relit la production fille
            }
            int rows = runRepository.cas(run.getId(), RunStatus.RUNNING, RunStatus.DONE_KO, null, now);
            if (rows == 1) {
                Optional<Run> fresh = runRepository.findById(run.getId());
                fresh.ifPresent(r -> {
                    r.setExitCode(500);
                    r.setDetails((r.getDetails() == null ? "" : r.getDetails() + " | ")
                            + (r.getJob().getType() == JobType.FILE_WATCH
                            ? "Réconcilié : le poll n'a pas conclu l'attente du fichier, considérée perdue après "
                            : "Réconcilié : l'orchestrateur a redémarré, l'exécution locale est considérée perdue après ")
                            + seuilMinutes + " min");
                    runRepository.save(r);
                    log.warn("Run {} ORPHELIN réconcilié (type {}, age {} s) -> DONE_KO",
                            r.getId(), r.getJob().getType(), age.toSeconds());
                });
            }
        }
    }

    /** Utilitaire de lecture (UI) : run d'une étape donnée. */
    public Optional<Run> findRun(Production production, Long chainStepId) {
        return runRepository.findByProductionIdAndChainStepId(production.getId(), chainStepId)
                .stream().findFirst();
    }
}
