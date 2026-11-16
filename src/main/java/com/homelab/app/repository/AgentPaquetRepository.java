package com.homelab.app.repository;

import com.homelab.app.domain.AgentPaquet;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface AgentPaquetRepository extends JpaRepository<AgentPaquet, Long> {

    Optional<AgentPaquet> findByVersion(String version);

    List<AgentPaquet> findAllByOrderByIdDesc();
}
