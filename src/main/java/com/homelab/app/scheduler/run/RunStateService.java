package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Job;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.AlertService;
import com.homelab.app.scheduler.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Transitions d'état d'un run et d'une production — toutes passent par compare-and-swap SQL
 * dans une transaction dédiée (REQUIRES_NEW) afin d'être immédiatement commitées avant
 * tout lancement de thread asynchrone d'exécuteur.
 */
@Service
public class RunStateService {

    private static final Logger log = LoggerFactory.getLogger(RunStateService.class);

    private final RunRepository runRepository;
    private final ProductionRepository productionRepository;
    private final SchedulerMetrics metrics;
    private final AlertService alerts;
    private final ClockService clock;
    /** Publie {@link com.homelab.app.scheduler.AvancementDemande} (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher evenements;

    public RunStateService(RunRepository runRepository, ProductionRepository productionRepository,
                           SchedulerMetrics metrics, AlertService alerts, ClockService clock) {
        this.runRepository = runRepository;
        this.productionRepository = productionRepository;
        this.metrics = metrics;
        this.alerts = alerts;
        this.clock = clock;
    }

    /**
     * PENDING -> RUNNING (CAS). Commité immédiatement avant le lancement du worker.
     * {@code startedAt} = début de la tentative en cours (remplacé à chaque tentative) : le seuil
     * d'orphelin, le dépassement de durée et la durée prévue portent sur la tentative, sans les
     * tentatives précédentes ni les délais de relance.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRunning(Run run) {
        Instant now = clock.now();
        int rows = runRepository.cas(run.getId(), RunStatus.PENDING, RunStatus.RUNNING, now, null);
        if (rows == 1) {
            Optional<Run> fresh = runRepository.findById(run.getId());
            fresh.ifPresent(r -> {
                r.setStartedAt(now);
                r.setAttempt((r.getAttempt() == null ? 0 : r.getAttempt()) + 1);
                r.setNextAttemptAt(null);
                runRepository.saveAndFlush(r);
            });
            metrics.runDispatched();
            return true;
        }
        return false;
    }

    /**
     * Référence de sortie d'un run encore RUNNING (ex. Job k8s créé), par un UPDATE ciblé conditionné au
     * statut : aucune autre colonne n'est touchée, et une transition survenue depuis le CAS PENDING ->
     * RUNNING (abort, autre instance) n'est pas écrasée. Renvoie faux si le run n'est plus RUNNING.
     * REQUIRES_NEW comme les autres écritures du moteur (appelable depuis un rappel afterCommit).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean referencerSiRunning(Long runId, String outputRef) {
        return runRepository.updateOutputRefIfRunning(runId, truncate(outputRef, 32768)) == 1;
    }

    /** * -> DONE_OK / DONE_KO (CAS avec l'état lu avant l'appel). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markTerminal(Run run, RunStatus finalStatus, Integer exitCode, String outputRef, String details) {
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        if (fresh.getStatus() == RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, résultat exécuteur ignoré", run.getId());
            return;
        }
        Instant now = clock.now();
        int rows = runRepository.cas(run.getId(), fresh.getStatus(), finalStatus, fresh.getStartedAt(), now);
        if (rows != 1) {
            log.warn("Run {} : transition {} -> {} perdue (état modifié entre-temps)", run.getId(), fresh.getStatus(), finalStatus);
            return;
        }
        Run saved = runRepository.findById(run.getId()).orElseThrow();
        saved.setExitCode(exitCode);
        if (outputRef != null) {
            saved.setOutputRef(truncate(outputRef, 32768));
        }
        if (details != null) {
            saved.setDetails(truncate(details, 32 * 1024));
        }
        runRepository.saveAndFlush(saved);
        log.info("Run {} (production {}) -> {}", run.getId(), saved.getProduction().getId(), finalStatus);
        demanderAvancement(run.getId());
        metrics.runTermine(saved.getJob().getType().name(), finalStatus.name());
        if (finalStatus == RunStatus.DONE_KO) {
            // aiguillage et envoi après le commit, hors de cette transaction ; ne lève jamais d'exception
            alerts.runFailed(saved);
        }
    }

    /**
     * Échec d'exécution (appelé depuis le thread de l'exécuteur).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handleFailure(Run run, Integer exitCode, String details) {
        if (run == null || run.getId() == null) {
            return;
        }
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        if (fresh.getStatus() == RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, retry annulé", run.getId());
            return;
        }
        Job job = fresh.getJob();
        int retries = job.getRetryCount() != null ? job.getRetryCount() : 0;
        int attempt = fresh.getAttempt() != null ? fresh.getAttempt() : 0;
        if (attempt < 1 + retries) {
            long delayMs = (job.getRetryDelaySeconds() != null
                    ? job.getRetryDelaySeconds() : 60) * 1000L;
            int rows = runRepository.cas(run.getId(), fresh.getStatus(), RunStatus.PENDING,
                    fresh.getStartedAt(), null);
            if (rows == 1) {
                Run saved = runRepository.findById(run.getId()).orElseThrow();
                saved.setNextAttemptAt(clock.now().plusMillis(delayMs));
                saved.setExitCode(exitCode);
                if (details != null) {
                    saved.setDetails(truncate(details, 32 * 1024));
                }
                runRepository.saveAndFlush(saved);
                log.warn("Run {} en échec, tentative suivante dans {} s ({}/{})",
                        run.getId(), delayMs / 1000, attempt, 1 + retries);
                return;
            }
        }
        markTerminal(fresh, RunStatus.DONE_KO, exitCode, fresh.getOutputRef(), details);
    }

    /** Transition CAS générique sur un run (WAITING->PENDING, WAITING->SKIPPED, etc.). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean casRun(Long runId, RunStatus expected, RunStatus target) {
        Instant endedAt = (target == RunStatus.SKIPPED || target == RunStatus.ABORTED) ? clock.now() : null;
        int rows = runRepository.cas(runId, expected, target, null, endedAt);
        if (rows == 1 && (target == RunStatus.SKIPPED || target == RunStatus.ABORTED || target == RunStatus.DONE_OK
                || target == RunStatus.DONE_KO)) {
            demanderAvancement(runId);
        }
        return rows == 1;
    }

    /** Annonce qu'un run a changé d'état ; livrée après le commit de cette transaction, ne lève jamais d'exception. */
    private void demanderAvancement(Long runId) {
        if (evenements != null) {
            try {
                evenements.publishEvent(new com.homelab.app.scheduler.AvancementDemande(runId));
            } catch (RuntimeException e) {
                log.warn("Publication de la demande d'avancement impossible (le tick prendra le relais)", e);
            }
        }
    }

    /** Statuts d'un run non terminé : leur présence interdit la fin de la production. */
    static final List<RunStatus> RUNS_ACTIFS =
            List.of(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.HELD);

    /**
     * Transition CAS sur une production (PENDING->RUNNING, RUNNING->DONE_OK/DONE_KO).
     * <p>
     * Vers un statut terminal, le CAS n'aboutit que si aucun run de la production n'est encore
     * WAITING / PENDING / RUNNING / HELD ({@link ProductionRepository#casTerminal}). La ligne de
     * production est d'abord verrouillée (FOR UPDATE, le même verrou que la reprise et le forçage) :
     * l'UPDATE conditionnel est ensuite une nouvelle instruction, dont l'instantané (READ COMMITTED)
     * voit les runs remis en WAITING par une action opérateur commitée pendant l'attente du verrou.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int casProduction(Long prodId, ProductionStatus expected, ProductionStatus target,
                             Instant startedAt, Instant endedAt) {
        if (target == ProductionStatus.DONE_OK || target == ProductionStatus.DONE_KO
                || target == ProductionStatus.ABORTED) {
            if (productionRepository.findByIdForUpdate(prodId).isEmpty()) {
                return 0;
            }
            return productionRepository.casTerminal(prodId, expected, target, startedAt, endedAt, RUNS_ACTIFS);
        }
        return productionRepository.cas(prodId, expected, target, startedAt, endedAt);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }
}
