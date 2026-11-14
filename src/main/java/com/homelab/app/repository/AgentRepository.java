package com.homelab.app.repository;

import com.homelab.app.domain.Agent;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface AgentRepository extends JpaRepository<Agent, Long> {

    /** Authentification : l'agent est retrouvé par l'empreinte SHA-256 de son jeton, jamais par le jeton. */
    Optional<Agent> findByJetonEmpreinte(String jetonEmpreinte);

    Optional<Agent> findByNom(String nom);

    /** Verrou de ligne sur l'agent (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Agent a where a.id = :id")
    Optional<Agent> lockById(@Param("id") Long id);

    /** Versions annoncées par les agents déjà connectés (de quoi trouver la plus haute), sans charger les entités. */
    @Query("select a.version from Agent a where a.version is not null")
    List<String> versionsAnnoncees();
}
