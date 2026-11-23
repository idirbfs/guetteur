package com.homelab.app.execution;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * Archive des productions terminées (PostgreSQL) vue du moteur Redis : relit une production close qui n'est plus dans le
 * magasin pour la recharger quand un opérateur agit dessus (reprise, forçage OK, relance).
 */
public interface ArchiveProductions {

    /** Production archivée (état et runs) ; vide si l'archive ne la connaît pas. */
    Optional<ProductionArchivee> lire(long productionId);

    /** Production archivée qui possède ce run ; vide si l'archive ne le connaît pas. */
    OptionalLong productionDuRun(long runId);

    /**
     * Marque la ligne d'archive « réactivée » : la prochaine archive de la production la remplacera au lieu de l'ignorer.
     * Sans effet tant que l'archiveur (lot 9) n'existe pas : c'est son point d'accroche.
     */
    default void marquerReactivee(long productionId) {
    }
}
