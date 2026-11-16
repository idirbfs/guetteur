package com.homelab.app.repository;

import com.homelab.app.domain.SautEtapePrevu;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;

public interface SautEtapePrevuRepository extends JpaRepository<SautEtapePrevu, Long> {

    List<SautEtapePrevu> findByChainStepIdOrderByDateProduction(Long chainStepId);

    boolean existsByChainStepIdAndDateProduction(Long chainStepId, LocalDate dateProduction);

    /**
     * Consomme (supprime) le saut prévu d'une étape pour une date ; renvoie 1 s'il existait. Suppression ciblée :
     * deux créations concurrentes de production ne consomment le saut qu'une fois.
     */
    @Modifying
    @Query(value = "DELETE FROM saut_etape_prevu WHERE chain_step_id = :etape AND date_production = :jour",
            nativeQuery = true)
    int consommer(@Param("etape") Long etapeId, @Param("jour") LocalDate jour);
}
