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
                        com.homelab.app.scheduler.NotificationService notifications) {
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.dependencyRepository = dependencyRepository;
        this.metrics = metrics;
        this.notifications = notifications;
        this.executors = executorList.stream()
                .collect(Collectors.toMap(RunExecutor::type, Function.identity()));
    }

    private final com.homelab.app.scheduler.SchedulerMetrics metrics;
    private final com.homelab.app.scheduler.NotificationService notifications;

    /**
     * Avance les productions actives d'un cran. Synchronisé : appelé par le
     * tick planifié ET par les lancements manuels / tests.
     */
    public synchronized void advance() {
        List<Production> active = productionRepository
                .findByStatusIn(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING));
        for (Production production : active) {
            try {
                advanceProduction(production);
            } catch (Exception e) {
                log.error("Echec d'avancement de la production {}", production.getId(), e);
            }
        }
    }

    private void advanceProduction(Production production) {
        Instant now = Instant.now();
        List<Run> runs = runRepository.findByProductionId(production.getId());

        boolean progress = false;
        for (Run run : runs) {
            progress |= processRun(run, now);
        }
        reconcile(production, runs, now);
    }

    private boolean processRun(Run run, Instant now) {
        switch (run.getStatus()) {
            case WAITING: {
                DependencyOutcome outcome = evaluateDependencies(run);
                if (outcome == DependencyOutcome.NOT_YET) {
                    return false;
                }
                if (outcome == DependencyOutcome.FAIL_PROPAGATE) {
                    return transition(run, RunStatus.SKIPPED, now, "Étape prérequise non remplie");
                }
                return transition(run, RunStatus.PENDING, now, null);
            }
            case PENDING: {
                if (run.getNextAttemptAt() != null && now.isBefore(run.getNextAttemptAt())) {
                    return false; // retry différé
                }
                // garde-fou anti double-dispatch : le run peut avoir été
                // marqué RUNNING par un autre chemin (restart du pod, op reprise...)
                Optional<Run> fresh = runRepository.findById(run.getId());
                if (fresh.isPresent() && fresh.get().getStatus() != RunStatus.PENDING) {
                    log.info("Run {} n'est plus PENDING ({}), dispatch annulé", run.getId(), fresh.get().getStatus());
                    return false;
                }
                RunExecutor executor = executors.get(run.getJob().getType());
                if (executor == null) {
                    return transition(run, RunStatus.DONE_KO, now,
                            "Aucun exécuteur disponible pour le type " + run.getJob().getType());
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

    private DependencyOutcome evaluateDependencies(Run run) {
        if (run.getChainStep() == null) {
            return DependencyOutcome.SATISFIED;
        }
        List<ChainDependency> deps = dependencyRepository
                .findByStepChainId(run.getChainStep().getChain().getId()).stream()
                .filter(dep -> dep.getStep().getId().equals(run.getChainStep().getId()))
                .toList();

        for (ChainDependency dep : deps) {
            List<Run> prereqRuns = runRepository.findByProductionIdAndChainStepId(
                    run.getProduction().getId(), dep.getDependsOnStep().getId());
            if (prereqRuns.isEmpty()) {
                return DependencyOutcome.NOT_YET;
            }
            RunStatus st = prereqRuns.get(0).getStatus();
            if (st == RunStatus.WAITING || st == RunStatus.PENDING || st == RunStatus.RUNNING || st == RunStatus.HELD) {
                return DependencyOutcome.NOT_YET;
            }
            boolean ok = st == RunStatus.DONE_OK;
            boolean failed = st == RunStatus.DONE_KO || st == RunStatus.ABORTED;
            boolean skipped = st == RunStatus.SKIPPED;

            DependencyCondition condition =
                    dep.getCondition() != null ? dep.getCondition() : DependencyCondition.ON_SUCCESS;
            switch (condition) {
                case ON_SUCCESS:
                    // enchaîner seulement si le prérequis a bien fini ; sinon on saute l'étape
                    return ok ? DependencyOutcome.SATISFIED : DependencyOutcome.FAIL_PROPAGATE;
                case ON_FAILURE:
                    // enchaîner seulement sur échec / saut du prérequis
                    return (failed || skipped) ? DependencyOutcome.SATISFIED : DependencyOutcome.FAIL_PROPAGATE;
                case ALWAYS:
                default:
                    // s'enchaîne quel que soit le sort du prérequis
                    continue;
            }
        }
        return DependencyOutcome.SATISFIED;
    }

    /** Réévalue le statut global de la production. */
    private void reconcile(Production production, List<Run> runs, Instant now) {
        boolean allTerminal = runs.stream()
                .allMatch(r -> r.getStatus() == RunStatus.DONE_OK || r.getStatus() == RunStatus.DONE_KO
                        || r.getStatus() == RunStatus.ABORTED || r.getStatus() == RunStatus.SKIPPED);
        if (allTerminal && !runs.isEmpty()) {
            boolean ko = runs.stream()
                    .anyMatch(r -> r.getStatus() == RunStatus.DONE_KO || r.getStatus() == RunStatus.ABORTED);
            ProductionStatus target = ko ? ProductionStatus.DONE_KO : ProductionStatus.DONE_OK;
            if (production.getStatus() != target) {
                production.setStatus(target);
                production.setEndedAt(now);
                productionRepository.save(production);
                log.info("Production {} terminée : {}", production.getId(), target);
                if (target == ProductionStatus.DONE_KO) {
                    metrics.productionKo();
                    notifications.productionFailed(production);
                }
            }
            return;
        }
        if (production.getStatus() == ProductionStatus.PENDING) {
            production.setStatus(ProductionStatus.RUNNING);
            production.setStartedAt(now);
            productionRepository.save(production);
        }
    }

    // ---- Points d'entrée des exécuteurs ----
    // (transitions gérées par RunStateService : markRunning / markTerminal / handleFailure)

    private boolean transition(Run run, RunStatus newStatus, Instant now, String details) {
        run.setStatus(newStatus);
        if (newStatus == RunStatus.SKIPPED) {
            run.setEndedAt(now);
        }
        if (details != null) {
            run.setDetails(details);
        }
        runRepository.save(run);
        return true;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }

    /** Utilitaire de lecture (UI) : run d'une étape donnée. */
    public Optional<Run> findRun(Production production, Long chainStepId) {
        return runRepository.findByProductionIdAndChainStepId(production.getId(), chainStepId)
                .stream().findFirst();
    }
}
