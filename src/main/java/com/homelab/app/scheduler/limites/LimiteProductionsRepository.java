package com.homelab.app.scheduler.limites;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

public interface LimiteProductionsRepository extends JpaRepository<LimiteProductions, Long> {

    Optional<LimiteProductions> findByEnvironmentId(Long environmentId);

    Optional<LimiteProductions> findByChainId(Long chainId);

    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("delete from LimiteProductions l where l.environmentId = :id")
    int supprimerParEnvironnement(Long id);

    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("delete from LimiteProductions l where l.chainId = :id")
    int supprimerParApplication(Long id);
}
