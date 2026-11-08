package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Job;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Transitions d'état d'un run — la totalité passe par compare-and-swap SQL
 * (UPDATE ... WHERE id = ? AND status = ?, cadrage jalon 2).
 * Un run ABORTED ne peut jamais être écrasé par un retour d'exécuteur.
 */
@Service
public class RunStateService {

    private static final Logger log = LoggerFactory.getLogger(RunStateService.class);

    private final RunRepository runRepository;
    private final SchedulerMetrics metrics;
    private final NotificationService notifications;
    private final ClockService clock;

    public RunStateService(RunRepository runRepository, SchedulerMetrics metrics,
                           NotificationService notifications, ClockService clock) {
        this.runRepository = runRepository;
        this.metrics = metrics;
        this.notifications = notifications;
        this.clock = clock;
    }

    /** PENDING -> RUNNING (CAS). Retourne false si l'état a déjà changé. */
    @Transactional
    public boolean markRunning(Run run) {
        Instant now = clock.now();
        int rows = runRepository.cas(run.getId(), RunStatus.PENDING, RunStatus.RUNNING, now, null);
        if (rows == 1) {
            Optional<Run> fresh = runRepository.findById(run.getId());
            fresh.ifPresent(r -> {
                r.setAttempt((r.getAttempt() == null ? 0 : r.getAttempt()) + 1);
                r.setNextAttemptAt(null);
                runRepository.save(r);
            });
            metrics.runDispatched();
            log.info("markRunning run={} rows=1", run.getId());
            return true;
        }
        log.warn("markRunning run={} rows=0 (état changé)", run.getId());
        return false;
    }

    /** * -> DONE_OK / DONE_KO (CAS avec l'état lu avant l'appel). */
    @Transactional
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
        runRepository.save(saved);
        log.info("Run {} (production {}) -> {}", run.getId(), saved.getProduction().getId(), finalStatus);
        if (finalStatus == RunStatus.DONE_KO) {
            notifications.runFailed(saved);
        }
    }

    /**
     * Échec d'exécution (appelé depuis le thread de l'exécuteur).
     * Décision à l'état présent dans la base (pas de supposition de son côté) :
     *  - RUNNING  : retry différé (PENDING + next_attempt_at) si des tentatives restent, sinon DONE_KO ;
     *  - PENDING  : jamais terminal — on recale uniquement la tentative suivante ;
     *  - ABORTED  : acte opérateur, on n'y touche pas.
     *  (autres états : ignorés : le moteur régira)
     */
    @Transactional
    public void handleFailure(Run run, Integer exitCode, String details) {
        if (run == null || run.getId() == null) {
            return;
        }
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        switch (fresh.getStatus()) {
            case ABORTED -> {
                log.info("Run {} déjà ABORTED par un opérateur, retry annulé", run.getId());
                return;
            }
            case PENDING -> {
                // une tentative fut dispatchée mais n'a jamais démarré : on recale la tentative
                long delayMs = (fresh.getJob().getRetryDelaySeconds() != null
                        ? fresh.getJob().getRetryDelaySeconds() : 60) * 1000L;
                fresh.setNextAttemptAt(clock.now().plusMillis(delayMs));
                fresh.setExitCode(exitCode);
                if (details != null) {
                    fresh.setDetails(truncate(details, 32 * 1024));
                }
                runRepository.save(fresh);
                return;
            }
            case RUNNING -> {
                Job job = fresh.getJob();
                int retries = job.getRetryCount() != null ? job.getRetryCount() : 0;
                int attempt = fresh.getAttempt() != null ? fresh.getAttempt() : 0;
                if (attempt < 1 + retries) {
                    long delayMs = (job.getRetryDelaySeconds() != null
                            ? job.getRetryDelaySeconds() : 60) * 1000L;
                    // RUNNING -> PENDING (CAS jalon 2), plus next_attempt_at
                    int rows = runRepository.cas(run.getId(), RunStatus.RUNNING, RunStatus.PENDING,
                            fresh.getStartedAt(), null);
                    if (rows == 1) {
                        Run saved = runRepository.findById(run.getId()).orElseThrow();
                        saved.setNextAttemptAt(clock.now().plusMillis(delayMs));
                        saved.setExitCode(exitCode);
                        if (details != null) {
                            saved.setDetails(truncate(details, 32 * 1024));
                        }
                        runRepository.save(saved);
                        log.warn("Run {} en échec, tentative suivante dans {} s ({}/{})",
                                run.getId(), delayMs / 1000, attempt, 1 + retries);
                        return;
                    }
                }
                markTerminal(fresh, RunStatus.DONE_KO, exitCode, fresh.getOutputRef(), details);
            }
            default -> { /* états gérés par le moteur */ }
        }
    }

    /** Vole la transition générique depuis un état attendu (WAITING/HOLD etc.). */
    @Transactional
    public boolean casRun(Long runId, RunStatus expected, RunStatus target) {
        Instant now = clock.now();
        if (expected == RunStatus.PENDING) {
            int rows = runRepository.cas(runId, expected, target, null, null);
            if (rows == 1) {
                setEndedIfSkip(runId, target);
                return true;
            }
            return false;
        }
        // pour HOLD/WAITING/etc : lecture+CAS par l'état attendu courant
        int rows;
        switch (expected) {
            case WAITING -> rows = runRepository.cas(runId, RunStatus.WAITING, target, null, null);
            case HELD -> rows = runRepository.cas(runId, RunStatus.HELD, target, null, null);
            case PENDING -> rows = runRepository.cas(runId, RunStatus.PENDING, target, null, null);
            case RUNNING -> rows = runRepository.cas(runId, RunStatus.RUNNING, target, null, null);
            default -> { return false; }
        }
        if (rows == 1) {
            setEndedIfSkip(runId, target);
            return true;
        }
        return false;
    }

    private void setEndedIfSkip(Long runId, RunStatus target) {
        if (target == RunStatus.SKIPPED || target == RunStatus.ABORTED) {
            runRepository.findById(runId).ifPresent(r -> {
                r.setEndedAt(clock.now());
                runRepository.save(r);
            });
        }
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }
}
