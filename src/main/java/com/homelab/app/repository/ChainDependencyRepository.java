package com.homelab.app.repository;

import com.homelab.app.domain.ChainDependency;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ChainDependencyRepository extends JpaRepository<ChainDependency, Long> {

    List<ChainDependency> findByStepChainId(Long chainId);

    /** Dépendances d'une chaîne sans entités liées (une seule requête) : étape, prérequis, condition, prérequis retiré. */
    @Query("select new com.homelab.app.scheduler.run.DependanceLegere(d.step.chain.id, d.step.id, d.dependsOnStep.id, d.condition, d.dependsOnStep.retired) "
            + "from ChainDependency d where d.step.chain.id = :chainId")
    List<com.homelab.app.scheduler.run.DependanceLegere> dependancesLegeres(@Param("chainId") Long chainId);

    /** Idem pour plusieurs chaînes en une seule requête (avancement de toutes les productions utiles d'une passe). */
    @Query("select new com.homelab.app.scheduler.run.DependanceLegere(d.step.chain.id, d.step.id, d.dependsOnStep.id, d.condition, d.dependsOnStep.retired) "
            + "from ChainDependency d where d.step.chain.id in :chainIds")
    List<com.homelab.app.scheduler.run.DependanceLegere> dependancesLegeresDesChaines(@Param("chainIds") java.util.Collection<Long> chainIds);

    /** Dépendances de la chaîne dont l'étape et le prérequis ne sont pas retirés. */
    @Query("select d from ChainDependency d where d.step.chain.id = :chainId"
            + " and d.step.retired = false and d.dependsOnStep.retired = false")
    List<ChainDependency> findActiveByChainId(@Param("chainId") Long chainId);
}
