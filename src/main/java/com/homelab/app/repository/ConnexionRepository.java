package com.homelab.app.repository;

import com.homelab.app.domain.Connexion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ConnexionRepository extends JpaRepository<Connexion, Long> {

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = "partages")
    List<Connexion> findAllByOrderByName();

    Optional<Connexion> findByName(String name);

    boolean existsByName(String name);

    /** Connexions utilisables par l'environnement : propriétaire, partagées avec lui, ou globales (#281). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = "partages")
    @Query("select c from Connexion c where (c.environment.id = :env or exists (select 1 from c.partages p where p.id = :env) or (c.environment is null and not exists (select 1 from c.partages q))) order by c.name")
    List<Connexion> utilisablesPar(@Param("env") Long environmentId);

    /** Connexion de ce nom, si l'environnement peut l'utiliser (propriétaire, partage ou globale). */
    @Query("select c from Connexion c where c.name = :name and (c.environment.id = :env or exists (select 1 from c.partages p where p.id = :env) or (c.environment is null and not exists (select 1 from c.partages q)))")
    Optional<Connexion> utilisablePar(@Param("name") String name, @Param("env") Long environmentId);


    /** Environnement d'une chaîne. */
    @Query("select ch.environment.id from Chain ch where ch.id = :chainId")
    Optional<Long> environnementDeLaChaine(@Param("chainId") Long chainId);

    /** Environnement de la chaîne d'une production (celle qui exécute le run, fiable même si le job a été copié ou déplacé). */
    @Query("select p.chain.environment.id from Production p where p.id = :productionId")
    Optional<Long> environnementDeLaProduction(@Param("productionId") Long productionId);
}
