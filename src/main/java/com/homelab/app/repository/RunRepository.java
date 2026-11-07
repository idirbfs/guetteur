package com.homelab.app.repository;

import com.homelab.app.domain.Run;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RunRepository extends JpaRepository<Run, Long> {

    List<Run> findByProductionId(Long productionId);

    List<Run> findByStatusIn(List<com.homelab.app.domain.RunStatus> statuses);
}
