package com.homelab.app.repository;

import com.homelab.app.domain.EnvironmentProposal;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EnvironmentProposalRepository extends JpaRepository<EnvironmentProposal, Long> {
}
