package com.homelab.app.repository;

import com.homelab.app.domain.EnvironmentDraft;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface EnvironmentDraftRepository extends JpaRepository<EnvironmentDraft, Long> {

    Optional<EnvironmentDraft> findByEnvironmentIdAndOwner(Long environmentId, String owner);
}
