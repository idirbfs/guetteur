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

    /** Type de chaque job demandé ({@code [id, type]}) : cache des métriques de parallélisme (#147). */
    @Query("select j.id, j.type from Job j where j.id in :ids")
    List<Object[]> typesDe(@Param("ids") java.util.Collection<Long> ids);

    List<Job> findByChainIdOrderByName(Long chainId);

    /**
     * Page de jobs filtrée par application (chaîne) et environnement (facultatifs) et par fragment de nom ou de
     * description (motif LIKE en minuscules).
     */
    @Query("select j from Job j where (:chainId is null or j.chainId = :chainId) "
            + "and (:envId is null or j.chainId in (select c.id from Chain c where c.environment.id = :envId)) "
            + "and j.type <> com.homelab.app.domain.JobType.GATE "
            + "and j.type <> com.homelab.app.domain.JobType.ERREUR_APPLICATION "
            + "and (lower(j.name) like :motif or lower(coalesce(j.description, '')) like :motif)")
    Page<Job> rechercher(@Param("chainId") Long chainId, @Param("envId") Long envId, @Param("motif") String motif, Pageable pageable);

    /** Jobs d'un environnement : ceux dont la chaîne propriétaire y est. */
    @Query("select j from Job j where j.chainId in (select c.id from Chain c where c.environment.id = :envId) order by j.name")
    List<Job> findDeLEnvironnement(@Param("envId") Long envId);

    boolean existsByChainIdAndNameIgnoreCase(Long chainId, String name);

    /** Jobs de ces types, de tous les environnements (usage des connexions, #281). */
    List<Job> findByTypeIn(java.util.Collection<com.homelab.app.domain.JobType> types);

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

    /** Les exemplaires dont l'origine est supprimée perdent leur lien {@code copie_de}. */
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query(value = "update job set copie_de = null where copie_de in (:ids)", nativeQuery = true)
    void oublierLOrigine(@Param("ids") List<Long> ids);

    /** Vrai si au moins un run désigne ce job ({@code run.job_id} sans cascade : le job n'est alors pas supprimable). */
    @Query("select count(r) > 0 from Run r where r.job.id = :jobId")
    boolean aDesRuns(@Param("jobId") Long jobId);

    /** Parmi les jobs donnés, noms de ceux qu'un run d'une AUTRE application désigne (copies faites avant V43). */
    @Query("select distinct j.name from Job j, Run r where r.job.id = j.id and j.id in :ids and r.production.chain.id <> :chainId order by j.name")
    List<String> nomsDesJobsUtilisesAilleurs(@Param("ids") List<Long> ids, @Param("chainId") Long chainId);

    /** Parmi les jobs donnés, noms de ceux que n'importe quel run désigne. */
    @Query("select distinct j.name from Job j, Run r where r.job.id = j.id and j.id in :ids order by j.name")
    List<String> nomsDesJobsAvecRuns(@Param("ids") List<Long> ids);
}
