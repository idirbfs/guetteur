package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Job;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Transitions d'état d'un run (partagées par le RunScheduler et les exécuteurs) :
 * passage en RUNNING, aboutissement OK/KO, mécanique de retry.
 */
@Service
public class RunStateService {

    private static final Logger log = LoggerFactory.getLogger(RunStateService.class);

    private final RunRepository runRepository;

    public RunStateService(RunRepository runRepository) {
        this.runRepository = runRepository;
    }

    @Transactional
    public void markRunning(Run run) {
        Instant now = Instant.now();
        run.setStatus(RunStatus.RUNNING);
        run.setStartedAt(now);
        run.setAttempt((run.getAttempt() == null ? 0 : run.getAttempt()) + 1);
        run.setNextAttemptAt(null);
        runRepository.save(run);
    }

    @Transactional
    public void markTerminal(Run run, RunStatus finalStatus, Integer exitCode, String outputRef, String details) {
        run.setStatus(finalStatus);
        run.setEndedAt(Instant.now());
        run.setExitCode(exitCode);
        if (outputRef != null) {
            run.setOutputRef(truncate(outputRef, 32768));
        }
        if (details != null) {
            run.setDetails(truncate(details, 32 * 1024));
        }
        runRepository.save(run);
        log.info("Run {} (production {}) -> {}", run.getId(), run.getProduction().getId(), finalStatus);
    }

    /**
     * Échec : si des tentatives restent (attempt < 1 + retryCount), run repassé
     * à PENDING avec une date de prochaine tentative, sinon DONE_KO.
     */
    @Transactional
    public void handleFailure(Run run, Integer exitCode, String details) {
        Job job = run.getJob();
        int retries = job.getRetryCount() != null ? job.getRetryCount() : 0;
        int attempt = run.getAttempt() != null ? run.getAttempt() : 0;
        if (attempt < 1 + retries) {
            long delayMs = (job.getRetryDelaySeconds() != null ? job.getRetryDelaySeconds() : 60) * 1000L;
            run.setStatus(RunStatus.PENDING);
            run.setNextAttemptAt(Instant.now().plusMillis(delayMs));
            run.setExitCode(exitCode);
            if (details != null) {
                run.setDetails(truncate(details, 32 * 1024));
            }
            runRepository.save(run);
            log.warn("Run {} en échec, tentative suivante dans {} s ({}/{})",
                    run.getId(), delayMs / 1000, attempt, 1 + retries);
            return;
        }
        markTerminal(run, RunStatus.DONE_KO, exitCode, run.getOutputRef(), details);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }
}
