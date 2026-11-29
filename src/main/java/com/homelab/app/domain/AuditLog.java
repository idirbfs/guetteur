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

    /** Run concerné par un geste ou un événement d'exploitation (#266), sinon nul. */
    @Column(name = "run_id")
    private Long runId;

    @Column(name = "production_id")
    private Long productionId;

    /** Motif saisi par l'opérateur (texte libre, jamais de secret). */
    @Column(length = 500)
    private String motif;

    /** Vrai pour un événement du moteur (liste fermée du journal d'exploitation). */
    @Column(nullable = false)
    private boolean systeme;

    public Long getRunId() { return runId; }
    public void setRunId(Long runId) { this.runId = runId; }
    public Long getProductionId() { return productionId; }
    public void setProductionId(Long productionId) { this.productionId = productionId; }
    public String getMotif() { return motif; }
    public void setMotif(String motif) { this.motif = motif; }
    public boolean isSysteme() { return systeme; }
    public void setSysteme(boolean systeme) { this.systeme = systeme; }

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
