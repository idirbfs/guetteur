package com.homelab.app.repository;

import com.homelab.app.domain.AgentOrdreEnAttente;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AgentOrdreEnAttenteRepository extends JpaRepository<AgentOrdreEnAttente, Long> {

    /** Ordres en attente d'un agent, dans l'ordre de leur enregistrement. */
    List<AgentOrdreEnAttente> findByAgentIdOrderById(Long agentId);
}
