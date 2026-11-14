package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Ordre destiné à un agent hors ligne (aujourd'hui : {@code ARRETER} d'un lancement), conservé jusqu'à sa reconnexion
 * puis rejoué.
 */
@Entity
@Table(name = "agent_ordre_en_attente")
public class AgentOrdreEnAttente {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "agent_id", nullable = false)
    private Long agentId;

    @Column(nullable = false, length = 16)
    private String type;

    @Column(name = "lancement_id", nullable = false, length = 36)
    private String lancementId;

    @Column(name = "cree_le", nullable = false)
    private Instant creeLe;

    public AgentOrdreEnAttente() {
    }

    public AgentOrdreEnAttente(Long agentId, String type, String lancementId) {
        this.agentId = agentId;
        this.type = type;
        this.lancementId = lancementId;
    }

    @PrePersist
    void avantCreation() {
        if (creeLe == null) {
            creeLe = Instant.now();
        }
    }

    public Long getId() { return id; }
    public Long getAgentId() { return agentId; }
    public void setAgentId(Long agentId) { this.agentId = agentId; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public String getLancementId() { return lancementId; }
    public void setLancementId(String lancementId) { this.lancementId = lancementId; }
    public Instant getCreeLe() { return creeLe; }
    public void setCreeLe(Instant creeLe) { this.creeLe = creeLe; }

    @Override
    public String toString() {
        return "AgentOrdreEnAttente{id=" + id + ", agentId=" + agentId + ", type=" + type + "}";
    }
}
