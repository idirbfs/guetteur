package com.homelab.app.repository;

import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface RunRepository extends JpaRepository<Run, Long> {

    List<Run> findByProductionId(Long productionId);

    List<Run> findByProductionIdAndChainStepId(Long productionId, Long chainStepId);

    List<Run> findByStatusIn(List<RunStatus> statuses);

    /** Transition compare-and-swap (jalon 2). Retourne 1 si l'état attendu était actuel. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :target," +
           " r.startedAt = coalesce(r.startedAt, :startedAt)," +
           " r.endedAt = coalesce(:endedAt, r.endedAt)" +
           " where r.id = :id and r.status = :expected")
    int cas(@Param("id") Long id,
            @Param("expected") RunStatus expected,
            @Param("target") RunStatus target,
            @Param("startedAt") Instant startedAt,
            @Param("endedAt") Instant endedAt);
}
