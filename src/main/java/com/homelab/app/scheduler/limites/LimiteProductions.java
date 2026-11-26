package com.homelab.app.scheduler.limites;

import jakarta.persistence.*;

import java.time.Instant;

/** Plafond de productions simultanées d'une portée : {@code GLOBAL} (id 0), {@code ENVIRONNEMENT} ou {@code APPLICATION}. */
@Entity
@Table(name = "limite_productions")
public class LimiteProductions {

    public static final long ID_GLOBAL = 0L;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 16)
    private String portee;

    @Column(name = "environment_id")
    private Long environmentId;

    @Column(name = "chain_id")
    private Long chainId;

    @Column(nullable = false)
    private int plafond;

    @Column(name = "modifie_par", length = 128)
    private String modifiePar;

    @Column(name = "modifie_le", nullable = false)
    private Instant modifieLe = Instant.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getPortee() { return portee; }
    public void setPortee(String portee) { this.portee = portee; }
    public Long getEnvironmentId() { return environmentId; }
    public void setEnvironmentId(Long environmentId) { this.environmentId = environmentId; }
    public Long getChainId() { return chainId; }
    public void setChainId(Long chainId) { this.chainId = chainId; }
    public int getPlafond() { return plafond; }
    public void setPlafond(int plafond) { this.plafond = plafond; }
    public String getModifiePar() { return modifiePar; }
    public void setModifiePar(String modifiePar) { this.modifiePar = modifiePar; }
    public Instant getModifieLe() { return modifieLe; }
    public void setModifieLe(Instant modifieLe) { this.modifieLe = modifieLe; }
}
