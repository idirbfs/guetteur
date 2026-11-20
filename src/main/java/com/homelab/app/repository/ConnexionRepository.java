package com.homelab.app.repository;

import com.homelab.app.domain.Connexion;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface ConnexionRepository extends JpaRepository<Connexion, Long> {

    List<Connexion> findByEnvironment_IdOrderByName(Long environmentId);

    Optional<Connexion> findByEnvironment_IdAndName(Long environmentId, String name);

    boolean existsByEnvironment_IdAndName(Long environmentId, String name);


    /** Environnement d'une chaîne. */
    @Query("select ch.environment.id from Chain ch where ch.id = :chainId")
    Optional<Long> environnementDeLaChaine(@Param("chainId") Long chainId);

    /** Environnement de la chaîne d'une production (celle qui exécute le run, fiable même si le job a été copié ou déplacé). */
    @Query("select p.chain.environment.id from Production p where p.id = :productionId")
    Optional<Long> environnementDeLaProduction(@Param("productionId") Long productionId);
}
