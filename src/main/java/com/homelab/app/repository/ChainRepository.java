package com.homelab.app.repository;

import com.homelab.app.domain.Chain;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChainRepository extends JpaRepository<Chain, Long> {

    List<Chain> findByApplicationIdOrderByName(Long applicationId);

    /** Incrémente la version de conception de la chaîne (participe à la transaction englobante). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Chain c set c.version = c.version + 1 where c.id = :id")
    int bumpVersion(@Param("id") Long id);

    /**
     * Verrou de version de la publication (compare-and-swap) : incrémente seulement si la version
     * courante est celle attendue. 0 ligne modifiée = la chaîne a changé entre-temps (ou n'existe pas).
     * La ligne reste verrouillée jusqu'à la fin de la transaction englobante : deux publications
     * concurrentes de la même chaîne sont sérialisées. Pas de clear du contexte : l'entité chargée
     * reste utilisable (sa version en mémoire est périmée, mais elle n'est jamais réécrite).
     */
    @Modifying(flushAutomatically = true)
    @Query("update Chain c set c.version = c.version + 1 where c.id = :id and c.version = :expected")
    int compareAndBump(@Param("id") Long id, @Param("expected") Long expected);

    /** Version courante lue en base (sans passer par une entité éventuellement périmée). */
    @Query("select c.version from Chain c where c.id = :id")
    Long currentVersion(@Param("id") Long id);
}
