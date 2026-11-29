package com.homelab.app.repository;

import com.homelab.app.domain.Ressource;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RessourceRepository extends JpaRepository<Ressource, Long> {

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = "partages")
    List<Ressource> findAllByOrderByName();

    boolean existsByNameIgnoreCase(String name);

    Optional<Ressource> findByNameIgnoreCase(String name);

    /** Ressources utilisables par l'environnement : propriétaire, partagées avec lui, ou globales (#281). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = "partages")
    @Query("select c from Ressource c where (c.environment.id = :env or exists (select 1 from c.partages p where p.id = :env) or (c.environment is null and not exists (select 1 from c.partages q))) order by c.name")
    List<Ressource> utilisablesPar(@Param("env") Long environmentId);

    /** Vrai si l'environnement peut utiliser cette ressource (propriétaire, partage ou globale). */
    @Query("select count(c) > 0 from Ressource c where c.id = :id and (c.environment.id = :env or exists (select 1 from c.partages p where p.id = :env) or (c.environment is null and not exists (select 1 from c.partages q)))")
    boolean utilisablePar(@Param("id") Long id, @Param("env") Long environmentId);

    /** Ressource de ce nom (insensible à la casse), si l'environnement peut l'utiliser. */
    @Query("select c from Ressource c where lower(c.name) = lower(:name) and (c.environment.id = :env or exists (select 1 from c.partages p where p.id = :env) or (c.environment is null and not exists (select 1 from c.partages q)))")
    Optional<Ressource> utilisablePar(@Param("name") String name, @Param("env") Long environmentId);

    /**
     * Verrou de ligne des ressources, par id croissant : ordre d'acquisition unique pour tous (aucun interblocage), et
     * exclusion entre fils et entre répliques le temps de la transaction d'acquisition.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Ressource r where r.id in :ids order by r.id")
    List<Ressource> verrouiller(@Param("ids") Collection<Long> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Ressource r where r.id = :id")
    Optional<Ressource> lockById(@Param("id") Long id);
}
