package com.homelab.app.repository;

import com.homelab.app.domain.Production;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDate;
import java.util.List;

public interface ProductionRepository extends JpaRepository<Production, Long> {

    List<Production> findByDateProductionOrderByChainAsc(LocalDate dateProduction);

    List<Production> findByChainIdOrderByDateProductionDesc(Long chainId);
}
