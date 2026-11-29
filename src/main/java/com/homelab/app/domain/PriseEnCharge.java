package com.homelab.app.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** Prise en charge d'un incident de l'écran Exploitation (#266) : qui s'en occupe, depuis quand. Clé = run de l'incident. */
@Entity
@Table(name = "prise_en_charge")
public class PriseEnCharge {

    @Id
    @Column(name = "run_id")
    private Long runId;

    @Column(name = "chain_id", nullable = false)
    private Long chainId;

    @Column(name = "environment_code", length = 64)
    private String environmentCode;

    @Column(nullable = false, length = 128)
    private String login;

    @Column(length = 256)
    private String nom;

    @Column(nullable = false)
    private Instant le;

    protected PriseEnCharge() {
    }

    public PriseEnCharge(Long runId, Long chainId, String environmentCode, String login, String nom, Instant le) {
        this.runId = runId;
        this.chainId = chainId;
        this.environmentCode = environmentCode;
        this.login = login;
        this.nom = nom;
        this.le = le;
    }

    public Long getRunId() { return runId; }
    public Long getChainId() { return chainId; }
    public String getEnvironmentCode() { return environmentCode; }
    public String getLogin() { return login; }
    public String getNom() { return nom; }
    public Instant getLe() { return le; }

    public void reprendre(String login, String nom, Instant le) {
        this.login = login;
        this.nom = nom;
        this.le = le;
    }
}
