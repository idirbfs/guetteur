package com.homelab.app.repository;

import com.homelab.app.domain.ProductionVariable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface ProductionVariableRepository extends JpaRepository<ProductionVariable, Long> {

    /** Entrées de la production (webhook, sous-chaîne parente), dans l'ordre d'enregistrement. */
    @Query("select v from ProductionVariable v where v.productionId = :p and v.runId is null order by v.id")
    List<ProductionVariable> entrees(@Param("p") Long productionId);

    /** Sorties des runs DONE_OK de la production, dans l'ordre d'enregistrement (la dernière l'emporte). */
    @Query("select v from ProductionVariable v where v.productionId = :p and v.runId is not null"
            + " and exists (select 1 from Run r where r.id = v.runId and r.status = com.homelab.app.domain.RunStatus.DONE_OK)"
            + " order by v.id")
    List<ProductionVariable> sorties(@Param("p") Long productionId);

    @Modifying
    @Query("delete from ProductionVariable v where v.runId = :r")
    int supprimerDuRun(@Param("r") Long runId);
}
