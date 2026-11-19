package com.homelab.app.repository;

import com.homelab.app.domain.Job;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface JobRepository extends JpaRepository<Job, Long> {

    List<Job> findByApplicationIdOrderByName(Long applicationId);

    /** Page de jobs filtrée par application (facultative) et par fragment de nom ou de description (motif LIKE en minuscules). */
    @Query("select j from Job j where (:appId is null or j.application.id = :appId) "
            + "and j.type <> com.homelab.app.domain.JobType.GATE "
            + "and j.type <> com.homelab.app.domain.JobType.ERREUR_APPLICATION "
            + "and (lower(j.name) like :motif or lower(coalesce(j.description, '')) like :motif)")
    Page<Job> rechercher(@Param("appId") Long appId, @Param("motif") String motif, Pageable pageable);

    /**
     * Jobs d'un environnement : ceux dont la chaîne propriétaire y est, et (jobs hérités sans chaîne propriétaire, jusqu'à
     * leur rattachement) ceux qu'une étape d'une chaîne de l'environnement utilise.
     */
    @Query("select j from Job j where j.chainId in (select c.id from Chain c where c.environment.id = :envId) "
            + "or j.id in (select s.job.id from ChainStep s where s.chain.environment.id = :envId) order by j.name")
    List<Job> findDeLEnvironnement(@Param("envId") Long envId);

    boolean existsByApplicationIdAndNameIgnoreCase(Long applicationId, String name);

    /** Verrou de ligne sur le job (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from Job j where j.id = :id")
    Optional<Job> lockById(@Param("id") Long id);

    /** Noms des jobs rattachés à un agent (garde de suppression de l'agent). */
    @Query("select j.name from Job j where j.agent.id = :agentId order by j.name")
    List<String> nomsDesJobsDeLAgent(@Param("agentId") Long agentId);

    /**
     * Page des jobs d'une chaîne : jobs de ses étapes non retirées (hors portes logiques), filtrés par fragment
     * de nom ou de description (motif LIKE en minuscules). Un job n'est compté qu'une fois même s'il porte plusieurs étapes.
     */
    @Query("select j from Job j where j.type <> com.homelab.app.domain.JobType.GATE "
            + "and j.id in (select s.job.id from ChainStep s where s.chain.id = :chainId and s.retired = false) "
            + "and (lower(j.name) like :motif or lower(coalesce(j.description, '')) like :motif)")
    Page<Job> rechercherParChaine(@Param("chainId") Long chainId, @Param("motif") String motif, Pageable pageable);
}
