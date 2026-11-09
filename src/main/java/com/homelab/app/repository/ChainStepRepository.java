package com.homelab.app.repository;

import com.homelab.app.domain.ChainStep;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChainStepRepository extends JpaRepository<ChainStep, Long> {

    List<ChainStep> findByChainIdOrderByOrderHintAscNameAsc(Long chainId);

    /** Étapes actives uniquement : les étapes retirées restent en base pour l'historique. */
    List<ChainStep> findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(Long chainId);

    /** Chaînes distinctes ayant au moins une étape non retirée sur ce job. */
    @Query("select distinct s.chain.id from ChainStep s where s.job.id = :jobId and s.retired = false")
    List<Long> findChainIdsUsingJob(@Param("jobId") Long jobId);
}
