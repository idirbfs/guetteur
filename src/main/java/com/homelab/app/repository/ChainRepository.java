package com.homelab.app.repository;

import com.homelab.app.domain.Chain;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ChainRepository extends JpaRepository<Chain, Long> {

    List<Chain> findByApplicationIdOrderByName(Long applicationId);
}
