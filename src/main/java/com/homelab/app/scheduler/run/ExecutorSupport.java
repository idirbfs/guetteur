package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;

/**
 * Utilitaires partagés des exécuteurs : passage en RUNNING,
 * aboutissement OK / KO avec gestion des tentatives (retries).
 */
public abstract class ExecutorSupport {

    private final RunStateService runState;

    protected ExecutorSupport(RunStateService runState) {
        this.runState = runState;
    }

    protected void start(Run run) {
        runState.markRunning(run);
    }

    protected void succeed(Run run, Integer exitCode, String outputRef, String details) {
        runState.markTerminal(run, RunStatus.DONE_OK, exitCode, outputRef, details);
    }

    /** Échec : le RunStateService gère les retries (run repassé en PENDING différé) ou le KO. */
    protected void fail(Run run, Integer exitCode, String details) {
        runState.handleFailure(run, exitCode, details);
    }
}
