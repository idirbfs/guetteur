package com.homelab.app.scheduler.run;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.RunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Transitions d'état d'un run (partagées par le RunScheduler et les exécuteurs) :
 * passage en RUNNING, aboutissement OK/KO, mécanique de retry.
 * NB : ne surcharge jamais un terminus posé par une action opérateur (ABORTED).
 */
@Service
public class RunStateService {

    private static final Logger log = LoggerFactory.getLogger(RunStateService.class);

    private final RunRepository runRepository;
    private final com.homelab.app.scheduler.SchedulerMetrics metrics;
    private final com.homelab.app.scheduler.NotificationService notifications;

    public RunStateService(RunRepository runRepository,
                           com.homelab.app.scheduler.SchedulerMetrics metrics,
                           com.homelab.app.scheduler.NotificationService notifications) {
        this.runRepository = runRepository;
        this.metrics = metrics;
        this.notifications = notifications;
    }

    @Transactional
    public void markRunning(Run run) {
        Run managed = runRepository.findById(run.getId()).orElse(run);
        managed.setStatus(com.homelab.app.domain.RunStatus.RUNNING);
        managed.setStartedAt(Instant.now());
        managed.setAttempt((managed.getAttempt() == null ? 0 : managed.getAttempt()) + 1);
        managed.setNextAttemptAt(null);
        runRepository.save(managed);
        metrics.runDispatched();
    }

    @Transactional
    public void markTerminal(Run run, com.homelab.app.domain.RunStatus finalStatus, Integer exitCode,
                             String outputRef, String details) {
        Run managed = runRepository.findById(run.getId()).orElse(run);
        if (managed.getStatus() == com.homelab.app.domain.RunStatus.ABORTED) {
            // une action opérateur a déjà clos le run : on n'écrase pas
            log.info("Run {} déjà ABORTED par un opérateur, résultat exécuteur ignoré", run.getId());
            return;
        }
        managed.setStatus(finalStatus);
        managed.setEndedAt(Instant.now());
        managed.setExitCode(exitCode);
        if (outputRef != null) {
            managed.setOutputRef(truncate(outputRef, 32768));
        }
        if (details != null) {
            managed.setDetails(truncate(details, 32 * 1024));
        }
        runRepository.save(managed);
        log.info("Run {} (production {}) -> {}", run.getId(), run.getProduction().getId(), finalStatus);
        if (finalStatus == com.homelab.app.domain.RunStatus.DONE_KO) {
            notifications.runFailed(managed);
        }
    }

    /**
     * Échec : si des tentatives restent (attempt < 1 + retryCount), run repassé
     * à PENDING avec une date de prochaine tentative, sinon DONE_KO.
     */
    @Transactional
    public void handleFailure(Run run, Integer exitCode, String details) {
        Run managed = runRepository.findById(run.getId()).orElse(run);
        if (managed.getStatus() == com.homelab.app.domain.RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, retry annulé", run.getId());
            return;
        }
        com.homelab.app.domain.Job job = managed.getJob();
        int retries = job.getRetryCount() != null ? job.getRetryCount() : 0;
        int attempt = managed.getAttempt() != null ? managed.getAttempt() : 0;
        if (attempt < 1 + retries) {
            long delayMs = (job.getRetryDelaySeconds() != null ? job.getRetryDelaySeconds() : 60) * 1000L;
            managed.setStatus(com.homelab.app.domain.RunStatus.PENDING);
            managed.setNextAttemptAt(Instant.now().plusMillis(delayMs));
            managed.setExitCode(exitCode);
            if (details != null) {
                managed.setDetails(truncate(details, 32 * 1024));
            }
            runRepository.save(managed);
            log.warn("Run {} en échec, tentative suivante dans {} s ({}/{})",
                    managed.getId(), delayMs / 1000, attempt, 1 + retries);
            return;
        }
        markTerminal(managed, com.homelab.app.domain.RunStatus.DONE_KO, exitCode, managed.getOutputRef(), details);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }
}
