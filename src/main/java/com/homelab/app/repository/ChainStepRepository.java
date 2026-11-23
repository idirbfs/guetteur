package com.homelab.app.repository;

import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.JobType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChainStepRepository extends JpaRepository<ChainStep, Long> {

    List<ChainStep> findByChainIdOrderByOrderHintAscNameAsc(Long chainId);

    /**
     * Étapes actives uniquement : les étapes retirées restent en base pour l'historique. Chaîne et job chargés dans la même
     * requête (#147 : sinon un SELECT du job par étape à chaque création de production, soit un par run créé).
     */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"chain", "job"})
    List<ChainStep> findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(Long chainId);

    /** Chaînes distinctes ayant au moins une étape non retirée sur ce job. */
    @Query("select distinct s.chain.id from ChainStep s where s.job.id = :jobId and s.retired = false")
    List<Long> findChainIdsUsingJob(@Param("jobId") Long jobId);

    /** Étapes non retirées dont le job est de ce type, avec leur chaîne et leur job (graphe des sous-chaînes). */
    @Query("select s from ChainStep s join fetch s.chain c join fetch c.environment join fetch s.job j"
            + " where s.retired = false and j.type = :type")
    List<ChainStep> findActiveByJobType(@Param("type") JobType type);

    /** Identifiants des étapes non retirées d'une chaîne (résumé des brouillons : étapes supprimées). */
    @Query("select s.id from ChainStep s where s.chain.id = :chainId and s.retired = false")
    List<Long> idsActifs(@Param("chainId") Long chainId);
}
