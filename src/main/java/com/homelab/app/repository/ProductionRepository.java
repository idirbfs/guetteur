package com.homelab.app.repository;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ProductionRepository extends JpaRepository<Production, Long> {

    List<Production> findByDateProductionOrderByChainAsc(LocalDate dateProduction);

    List<Production> findByChainIdOrderByDateProductionDesc(Long chainId);

    List<Production> findByStatusIn(List<ProductionStatus> statuses);

    Optional<Production> findByChainIdAndDateProduction(Long chainId, LocalDate dateProduction);

    /** Transition compare-and-swap (jalon 2) : 1 ligne modifiée si l'état attendu était actuel. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Production p set p.status = :target," +
           " p.startedAt = coalesce(p.startedAt, :startedAt)," +
           " p.endedAt = coalesce(:endedAt, p.endedAt)" +
           " where p.id = :id and p.status = :expected")
    int cas(@Param("id") Long id,
            @Param("expected") ProductionStatus expected,
            @Param("target") ProductionStatus target,
            @Param("startedAt") java.time.Instant startedAt,
            @Param("endedAt") java.time.Instant endedAt);
}
