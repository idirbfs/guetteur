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

    /**
     * Appelé une fois par passe d'avancement et par production, avant les {@link #poll} : permet de lire l'état de
     * toutes les exécutions en cours d'un coup (un appel réseau au lieu d'un par run). Sans effet par défaut.
     */
    default void preparerPoll(java.util.List<Run> enCours) {
    }

    /** Appelé après les {@link #poll} de la passe : libère ce que {@link #preparerPoll} a gardé. */
    default void terminerPoll() {
    }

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
