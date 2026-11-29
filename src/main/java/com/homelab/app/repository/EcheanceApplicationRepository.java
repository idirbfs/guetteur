package com.homelab.app.repository;

import com.homelab.app.domain.EcheanceApplication;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface EcheanceApplicationRepository extends JpaRepository<EcheanceApplication, Long> {

    List<EcheanceApplication> findByChainIdOrderById(Long chainId);

    List<EcheanceApplication> findByChainIdInOrderById(Collection<Long> chainIds);

    void deleteByChainId(Long chainId);
}
