package com.homelab.app.domain;

import jakarta.persistence.*;

import java.math.BigDecimal;

/**
 * Règle d'alerte d'une chaîne (au plus une, clé = identifiant de la chaîne) : alerte sur échec d'un run,
 * alerte sur dépassement de durée (durée prévue × facteur), webhook propre (vide = webhook global).
 */
@Entity
@Table(name = "alert_rule")
public class AlertRule {

    public static final BigDecimal FACTEUR_PAR_DEFAUT = new BigDecimal("2.0");

    @Id
    @Column(name = "chain_id")
    private Long chainId;

    @Column(name = "on_failure", nullable = false)
    private boolean onFailure;

    @Column(name = "on_overrun", nullable = false)
    private boolean onOverrun;

    @Column(name = "overrun_factor", nullable = false, precision = 4, scale = 1)
    private BigDecimal overrunFactor = FACTEUR_PAR_DEFAUT;

    @Column(name = "webhook_url", length = 500)
    private String webhookUrl;

    public AlertRule() {
    }

    public Long getChainId() {
        return chainId;
    }

    public void setChainId(Long chainId) {
        this.chainId = chainId;
    }

    public boolean isOnFailure() {
        return onFailure;
    }

    public void setOnFailure(boolean onFailure) {
        this.onFailure = onFailure;
    }

    public boolean isOnOverrun() {
        return onOverrun;
    }

    public void setOnOverrun(boolean onOverrun) {
        this.onOverrun = onOverrun;
    }

    public BigDecimal getOverrunFactor() {
        return overrunFactor;
    }

    public void setOverrunFactor(BigDecimal overrunFactor) {
        this.overrunFactor = overrunFactor;
    }

    public String getWebhookUrl() {
        return webhookUrl;
    }

    public void setWebhookUrl(String webhookUrl) {
        this.webhookUrl = webhookUrl;
    }
}
