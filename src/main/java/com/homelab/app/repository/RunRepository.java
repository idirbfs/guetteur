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

    /**
     * Reprise : remet en WAITING les runs de la production dont le statut figure dans {@code statuts},
     * compteurs remis à zéro (tentative, code retour, dates, prochain essai, sortie).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :waiting, r.attempt = 0, r.exitCode = null," +
           " r.startedAt = null, r.endedAt = null, r.nextAttemptAt = null, r.outputRef = null" +
           " where r.production.id = :productionId and r.status in :statuts")
    int resetForResume(@Param("productionId") Long productionId,
                       @Param("statuts") List<RunStatus> statuts,
                       @Param("waiting") RunStatus waiting);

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

    /** Met à jour uniquement le détail d'un run (requête ciblée, sans écraser les autres colonnes). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.details = :details where r.id = :id")
    int updateDetails(@Param("id") Long id, @Param("details") String details);

    /** Forçage OK d'un run en production close : seuls les runs SKIPPED repartent en WAITING (compteurs remis à zéro). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :waiting, r.attempt = 0, r.exitCode = null," +
           " r.startedAt = null, r.endedAt = null, r.nextAttemptAt = null, r.outputRef = null" +
           " where r.production.id = :productionId and r.status = :skipped")
    int resetSkippedForResume(@Param("productionId") Long productionId,
                              @Param("skipped") RunStatus skipped,
                              @Param("waiting") RunStatus waiting);

    /** Renseigne la date de fin d'un run qui n'en a pas (requête ciblée). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.endedAt = :endedAt where r.id = :id and r.endedAt is null")
    int setEndedAtIfNull(@Param("id") Long id, @Param("endedAt") Instant endedAt);
}
