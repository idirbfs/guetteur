package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "audit_log")
public class AuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Instant ts;

    @Column(nullable = false, length = 64)
    private String action;

    @Column(nullable = false)
    private String target;

    @Column(length = 64)
    private String who;

    @Column(columnDefinition = "text")
    private String details;

    /** Environnement concerné par la cible, résolu à l'écriture ; null si inconnu ou sans environnement. */
    @Column(name = "environment_code", length = 64)
    private String environmentCode;

    /** Chaîne (application) concernée par la cible ou ses éléments, sans clé étrangère : survit à la chaîne. */
    @Column(name = "chain_id")
    private Long chainId;

    public AuditLog() {
    }

    public AuditLog(String action, String target, String who, String details) {
        this.ts = Instant.now();
        this.action = action;
        this.target = target;
        this.who = who;
        this.details = details;
    }

    public Long getId() {
        return id;
    }

    public Instant getTs() {
        return ts;
    }

    public String getAction() {
        return action;
    }

    public String getTarget() {
        return target;
    }

    public String getWho() {
        return who;
    }

    public String getDetails() {
        return details;
    }

    public String getEnvironmentCode() {
        return environmentCode;
    }

    public void setEnvironmentCode(String environmentCode) {
        this.environmentCode = environmentCode;
    }

    public Long getChainId() {
        return chainId;
    }

    public void setChainId(Long chainId) {
        this.chainId = chainId;
    }
}
