package com.homelab.app.repository;

import com.homelab.app.domain.JobRessource;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface JobRessourceRepository extends JpaRepository<JobRessource, JobRessource.Cle> {

    /** Besoins d'un job, par ressource croissante (ordre d'acquisition). */
    List<JobRessource> findByJobIdOrderByRessourceId(Long jobId);

    List<JobRessource> findByJobIdInOrderByJobIdAscRessourceIdAsc(Collection<Long> jobIds);

    boolean existsByJobId(Long jobId);

    boolean existsByRessourceId(Long ressourceId);

    List<JobRessource> findByRessourceId(Long ressourceId);

    @Modifying
    @Query("delete from JobRessource j where j.jobId = :jobId")
    int supprimerDuJob(@Param("jobId") Long jobId);

    /** Tous les jobs qui consomment au moins une ressource (liste rafraîchie à chaque balayage, #147). */
    @Query("select distinct j.jobId from JobRessource j")
    List<Long> jobsConsommateurs();

    /** Parmi ces jobs, ceux qui consomment au moins une ressource (une requête pour tout un paquet). */
    @Query("select distinct j.jobId from JobRessource j where j.jobId in :jobIds")
    List<Long> jobsAvecBesoins(@Param("jobIds") Collection<Long> jobIds);
}
