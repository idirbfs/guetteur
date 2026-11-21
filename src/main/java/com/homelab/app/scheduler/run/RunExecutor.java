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
     * Vrai si la remise des runs de ce type est faite ailleurs que par le moteur (agents distants : par la réplique qui
     * tient la session de l'agent). {@link #dispatch} ne fait alors que signaler qu'un run est prêt : le moteur laisse le
     * run {@code PENDING} et ne compte pas cet appel comme un changement d'état.
     */
    /**
     * Vrai si {@link #dispatch} passe par {@code ExecutorSupport#start} pour le CAS PENDING -> RUNNING : le moteur peut alors
     * regrouper ce CAS par lot avant le lancement. Faux (défaut) : {@code dispatch} fait lui-même le CAS.
     */
    default boolean demarrageParLot() {
        return false;
    }

    /**
     * Places d'exécution libres (#92) : au-delà, un run prêt reste PENDING au lieu de passer RUNNING sans thread. Sans
     * limite par défaut (exécuteurs qui ne tiennent pas de thread pendant le run).
     */
    default int placesLibres() {
        return Integer.MAX_VALUE;
    }

    /**
     * Faux si CE run ne tient pas de thread pendant son exécution (job SIMULE en mode poll, alors que le même type a des
     * places pour son mode thread) : il n'est alors ni plafonné par {@link #placesLibres()} ni compté dans les places.
     */
    default boolean occupeUnePlace(Run run) {
        return true;
    }

    /**
     * Vrai si CE run s'exécute dans la JVM qui l'a lancé (perdu si elle s'arrête) alors que son type n'est pas compté parmi
     * les types locaux (exécuteur sondé par poll) : SIMULE en mode thread (#143). La réconciliation le traite alors comme un
     * run local : instance arrêtée = échec aussitôt (retries appliqués), au lieu d'attendre le seuil d'âge.
     */
    default boolean executionLocale(Run run) {
        return false;
    }

    default boolean remiseExterne() {
        return false;
    }

    /**
     * Vrai si l'état d'un run RUNNING de ce type ne se connaît qu'en l'interrogeant ({@link #poll}) : le moteur doit alors
     * le revisiter à chaque avancement. Faux pour les exécuteurs qui terminent eux-mêmes leurs runs (SHELL, HTTP, SSH…) :
     * leur fin arrive par événement.
     */
    default boolean sondeParPoll() {
        return false;
    }

    /**
     * Appelé une fois par passe d'avancement, avant les {@link #poll} : permet de lire l'état de toutes les exécutions
     * en cours de toutes les productions d'un coup (un appel réseau au lieu d'un par run ou par production). Sans effet par défaut.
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
