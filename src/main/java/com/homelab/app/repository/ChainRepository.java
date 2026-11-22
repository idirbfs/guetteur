package com.homelab.app.repository;

import com.homelab.app.domain.Chain;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ChainRepository extends JpaRepository<Chain, Long>, ChainRepositoryParDefaut {

    /** Identifiants de toutes les chaînes (réconciliation du catalogue de droits : aucune entité chargée). */
    @Query("select c.id from Chain c")
    List<Long> findAllIds();

    /** Chaînes d'un environnement portant ce nom exact (l'unicité est appliquée par les contrôleurs, pas par un index). */
    @Query("select c from Chain c where c.environment.id = :environmentId and c.name = :name order by c.id")
    List<Chain> findByEnvironmentIdAndName(@Param("environmentId") Long environmentId, @Param("name") String name);

    /**
     * Verrou de ligne sur la chaîne (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction. Pris en
     * premier par la création et la relance d'une production : elles attendent ainsi la fin d'une
     * publication en cours (dont le CAS de version verrouille la même ligne) et voient ses étapes.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from Chain c where c.id = :id")
    Optional<Chain> lockById(@Param("id") Long id);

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

    /** Versions courantes de ces chaînes : {@code [id, version]} (clé primaire, cache du graphe des dépendances #158). */
    @Query("select c.id, c.version from Chain c where c.id in :ids")
    List<Object[]> versions(@Param("ids") java.util.Collection<Long> ids);

    /** Version courante lue en base (sans passer par une entité éventuellement périmée). */
    @Query("select c.version from Chain c where c.id = :id")
    Long currentVersion(@Param("id") Long id);

    // Redéclarées pour lever l'ambiguïté avec CrudRepository ; implémentées par ChainRepositoryParDefautImpl.
    @Override
    <S extends Chain> S save(S chain);

    @Override
    <S extends Chain> S saveAndFlush(S chain);

    @Override
    <S extends Chain> List<S> saveAll(Iterable<S> chains);

    /** Chaînes d'un environnement. */
    @Query("select c from Chain c where c.environment.id = :environmentId order by c.name")
    List<Chain> findByEnvironmentIdOrderByName(@Param("environmentId") Long environmentId);

    @Query("select count(c) from Chain c where c.environment.id = :environmentId")
    long countByEnvironmentId(@Param("environmentId") Long environmentId);

    /** Écriture ciblée de la position dans le graphe de l'environnement (jamais par un save d'entité). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Chain c set c.envX = :x, c.envY = :y where c.id = :id")
    int positionner(@Param("id") Long id, @Param("x") Double x, @Param("y") Double y);
}
