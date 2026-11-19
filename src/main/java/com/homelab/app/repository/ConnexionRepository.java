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

    /** Environnement de la chaîne d'une production (repli quand le job n'a pas de chaîne propriétaire). */
    @Query("select ch.environment.id from Run r join r.production p join p.chain ch where r.id = :runId")
    Optional<Long> environnementDuRun(@Param("runId") Long runId);

    /** Environnement d'une chaîne. */
    @Query("select ch.environment.id from Chain ch where ch.id = :chainId")
    Optional<Long> environnementDeLaChaine(@Param("chainId") Long chainId);
}
