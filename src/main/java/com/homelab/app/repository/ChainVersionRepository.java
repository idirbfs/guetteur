package com.homelab.app.repository;

import com.homelab.app.domain.ChainVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChainVersionRepository extends JpaRepository<ChainVersion, Long> {

    List<ChainVersion> findByChainIdOrderByNumeroDesc(Long chainId);

    void deleteByChainId(Long chainId);
}
