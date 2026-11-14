package com.homelab.app.repository;

import com.homelab.app.domain.AgentOrdreEnAttente;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface AgentOrdreEnAttenteRepository extends JpaRepository<AgentOrdreEnAttente, Long> {

    /** Ordres en attente d'un agent, dans l'ordre de leur enregistrement. */
    List<AgentOrdreEnAttente> findByAgentIdOrderById(Long agentId);

    /**
     * Réserve un ordre en le supprimant (transaction propre) : une seule réplique ou un seul fil obtient 1, les autres 0.
     */
    @Transactional
    @Modifying
    @Query("delete from AgentOrdreEnAttente o where o.id = :id")
    int supprimer(@Param("id") Long id);
}
