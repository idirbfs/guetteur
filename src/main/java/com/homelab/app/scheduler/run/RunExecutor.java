package com.homelab.app.scheduler.run;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;

/**
 * Un exécuteur lancé chaque run puis (si besoin) interrogé aux ticks suivants.
 * Les implémentations locales (SHELL / HTTP) font la mise à jour terminale
 * elles-mêmes en asynchrone ; l'exécuteur K8S utilise poll().
 */
public interface RunExecutor {

    /** Type de jobs gérés par cet exécuteur. */
    JobType type();

    /** Démarre l'exécution (passe le run en RUNNING) ; ne bloque pas le tick. */
    void dispatch(Run run);

    /** Interrogation d'un run en RUNNING. Retourne true si l'état a changé. */
    default boolean poll(Run run) {
        return false;
    }

    /**
     * best effort : termine réellement le process de fond si possible.
     * Retourne true si quelque chose a été interrompu.
     */
    default boolean abort(Run run) {
        return false;
    }
}
