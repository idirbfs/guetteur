package com.homelab.app.repository;

import com.homelab.app.domain.ChainDependency;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChainDependencyRepository extends JpaRepository<ChainDependency, Long> {

    List<ChainDependency> findByStepChainId(Long chainId);
}
