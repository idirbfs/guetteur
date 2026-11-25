package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Configuration lue par le moteur Redis : prérequis, priorité et ressources des jobs, contexte de métriques, et entité
 * {@link Run} non persistée passée aux exécuteurs. Le moteur ne manipule que des identifiants : aucun secret ni payload
 * ne passe dans le magasin ; le payload n'est lu que pour construire le run remis à l'exécuteur.
 */
public interface SourceConfiguration {

    /** Prérequis d'une étape (conception {@code (chaîne, version)} ; prérequis retirés exclus). */
    record Prerequis(long etapeId, DependencyCondition condition) {
    }

    /** Étiquettes de métriques d'une chaîne : code d'environnement et nom de la chaîne. */
    record Contexte(String environnement, String chaine) {
    }

    /** Ce qu'une fin de run lit du job : retries, délai entre deux essais (s) et propagation de l'échec à la production. */
    record Fin(int retries, int delaiSecondes, boolean propagerErreur) {
    }

    /** Prérequis de l'étape dans la conception de la chaîne à cette version (gardés en cache par (chaîne, version)). */
    List<Prerequis> prerequis(long chaineId, int version, long etapeId);

    /**
     * Précharge, en quelques requêtes groupées, ce que le lancement d'un lot de runs relira un par un (chaînes, étapes, jobs avec leurs
     * ressources) : sans cela chaque run coûtait cinq lectures postgres en série sur le fil du moteur.
     */
    default void preparerLot(java.util.Collection<Long> chaines, java.util.Collection<Long> etapes, java.util.Collection<Long> jobs) {
    }

    /** Priorité du job (plus haute = prise en premier) ; 0 si inconnu. */
    int priorite(long jobId);

    /** Jetons que le job consomme, par ressource croissante (ordre d'acquisition) ; vide si aucun ou si le job est inconnu. */
    List<BesoinRessource> ressources(long jobId);

    /** Vrai si le job consomme des ressources. */
    default boolean aDesRessources(long jobId) {
        return !ressources(jobId).isEmpty();
    }

    /** Environnement et nom de la chaîne pour les métriques. */
    Contexte contexte(long chaineId);

    /**
     * Entité {@link Run} non persistée pour un exécuteur : job, étape, production, chaîne, statut du magasin et
     * {@code attempt = tentative - 1} (comme l'entité lue avant le CAS en mode postgres). Jamais sauvegardée.
     */
    Run construireRun(EtatProduction production, EtatRun run);

    /**
     * Charge en bloc la configuration (priorité, ressources, retries) des jobs donnés : l'évaluation d'une production en a
     * besoin run par run, et chaque lecture isolée coûte deux requêtes. Sans effet par défaut.
     */
    default void preparerConfigs(java.util.Collection<Long> idsJobs) {
    }

    /** Retries, délai de relance et propagation d'erreur du job ({@code 0 / 60 s / vrai} si le job est inconnu). */
    Fin fin(long jobId);

    /**
     * Payload du job (porte logique : opérateur). Lu pour décider, jamais copié dans le magasin ; {@code null} si le job est
     * inconnu.
     */
    String payload(long jobId);

    /** Timeout propre au job (s) ; {@code null} si le job n'en fixe pas ou est inconnu. */
    default Integer timeoutSecondes(long jobId) {
        return null;
    }

    /**
     * Message d'un job ERREUR_APPLICATION : payload lu, variables rendues, valeurs secrètes masquées, borné à la limite de la
     * colonne. Le résultat peut être écrit dans le magasin (aucun secret).
     *
     * @throws IllegalArgumentException payload illisible
     * @throws com.homelab.app.scheduler.run.UnknownVariableException variable inconnue
     */
    String messageErreur(EtatProduction production, EtatRun run);

    /** Lien exécutable entrant {@code départ -> chaîne} avec sa condition (liens entre applications). */
    record LienEntrant(long departId, DependencyCondition condition) {
    }

    /** Liens entrants de la chaîne (aucun par défaut : sources sans liens). */
    default List<LienEntrant> liensEntrants(long chaineId) {
        return List.of();
    }

    /**
     * Statut de la dernière production de la chaîne pour cette date dont l'occurrence est inférieure ou égale à celle demandée,
     * lue hors magasin (production archivée ou antérieure à la bascule) ; vide s'il n'y en a pas.
     */
    default Optional<com.homelab.app.domain.ProductionStatus> statutArchive(long chaineId, LocalDate date, int occurrence) {
        return Optional.empty();
    }

    /** Agent visé par le job (jobs AGENT), {@code null} si inconnu ou non AGENT : sa file reçoit le run prêt (lot 13). */
    default Long agentDuJob(long jobId) {
        return null;
    }
}
