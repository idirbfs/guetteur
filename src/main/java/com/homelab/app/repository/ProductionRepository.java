package com.homelab.app.repository;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface ProductionRepository extends JpaRepository<Production, Long> {

    List<Production> findByDateProductionOrderByChainAsc(LocalDate dateProduction);

    List<Production> findByChainIdOrderByDateProductionDesc(Long chainId);

    List<Production> findByStatusIn(List<ProductionStatus> statuses);

    Optional<Production> findByChainIdAndDateProduction(Long chainId, LocalDate dateProduction);
}
