package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;

import java.util.List;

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

    /** Prérequis de l'étape dans la conception de la chaîne à cette version (gardés en cache par (chaîne, version)). */
    List<Prerequis> prerequis(long chaineId, int version, long etapeId);

    /** Priorité du job (plus haute = prise en premier) ; 0 si inconnu. */
    int priorite(long jobId);

    /** Vrai si le job consomme des ressources (traité au lot 8 : le run n'est pas mis en file). */
    boolean aDesRessources(long jobId);

    /** Environnement et nom de la chaîne pour les métriques. */
    Contexte contexte(long chaineId);

    /**
     * Entité {@link Run} non persistée pour un exécuteur : job, étape, production, chaîne, statut du magasin et
     * {@code attempt = tentative - 1} (comme l'entité lue avant le CAS en mode postgres). Jamais sauvegardée.
     */
    Run construireRun(EtatProduction production, EtatRun run);
}
