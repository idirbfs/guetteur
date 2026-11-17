package com.homelab.app.repository;

import com.homelab.app.domain.RessourceJeton;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface RessourceJetonRepository extends JpaRepository<RessourceJeton, RessourceJeton.Cle> {

    List<RessourceJeton> findByRunId(Long runId);

    boolean existsByRunId(Long runId);

    List<RessourceJeton> findByRessourceId(Long ressourceId);

    boolean existsByRessourceId(Long ressourceId);

    @Query("select coalesce(sum(j.quantite), 0) from RessourceJeton j where j.ressourceId = :ressourceId")
    long utilise(@Param("ressourceId") Long ressourceId);

    /** (ressource, jetons utilisés) pour toutes les ressources qui en ont. */
    @Query("select j.ressourceId, sum(j.quantite) from RessourceJeton j group by j.ressourceId")
    List<Object[]> utilisations();

    @Modifying
    @Query("delete from RessourceJeton j where j.runId = :runId")
    int libererDuRun(@Param("runId") Long runId);

    /** Jetons dont le run n'est plus PENDING ni RUNNING (fin, abandon, reprise opérateur, crash). */
    @Modifying
    @Query("delete from RessourceJeton j where not exists (select 1 from Run r where r.id = j.runId and r.status in :actifs)")
    int libererDesRunsInactifs(@Param("actifs") Collection<com.homelab.app.domain.RunStatus> actifs);

    /** Jetons plus anciens que {@code limite} : candidats à l'expiration (TTL propre à chaque ressource, vérifié en Java). */
    @Query("select j from RessourceJeton j where j.acquisLe < :limite")
    List<RessourceJeton> plusAnciensQue(@Param("limite") java.time.Instant limite);

    /** Dernier {@code acquis_le} par run (une requête pour tout un paquet) : sert à exclure l'attente de jetons du SLA. */
    @Query("select j.runId, max(j.acquisLe) from RessourceJeton j where j.runId in :runIds group by j.runId")
    List<Object[]> dernierAcquisParRun(@Param("runIds") Collection<Long> runIds);

    /** Runs du paquet qui détiennent au moins un jeton. */
    @Query("select distinct j.runId from RessourceJeton j where j.runId in :runIds")
    List<Long> runsAvecJetons(@Param("runIds") Collection<Long> runIds);
}
