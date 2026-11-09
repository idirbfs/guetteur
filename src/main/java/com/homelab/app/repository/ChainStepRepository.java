package com.homelab.app.repository;

import com.homelab.app.domain.ChainStep;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChainStepRepository extends JpaRepository<ChainStep, Long> {

    List<ChainStep> findByChainIdOrderByOrderHintAscNameAsc(Long chainId);

    /** Étapes actives uniquement : les étapes retirées restent en base pour l'historique. */
    List<ChainStep> findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(Long chainId);
}
