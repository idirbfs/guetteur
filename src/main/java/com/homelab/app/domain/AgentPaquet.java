package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;

/** Paquet d'agent publié (métadonnées). Le contenu binaire vit dans {@code agent_paquet_contenu}, jamais chargé ici. */
@Entity
@Table(name = "agent_paquet")
public class AgentPaquet {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 32)
    private String version;

    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(nullable = false)
    private long taille;

    @Column(name = "java_minimum", nullable = false)
    private int javaMinimum;

    @Column(name = "cree_par", nullable = false, length = 128)
    private String creePar;

    @Column(name = "cree_le", nullable = false)
    private Instant creeLe;

    public AgentPaquet() {
    }

    @PrePersist
    void avantCreation() {
        if (creeLe == null) {
            creeLe = Instant.now();
        }
    }

    public Long getId() { return id; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public long getTaille() { return taille; }
    public void setTaille(long taille) { this.taille = taille; }
    public int getJavaMinimum() { return javaMinimum; }
    public void setJavaMinimum(int javaMinimum) { this.javaMinimum = javaMinimum; }
    public String getCreePar() { return creePar; }
    public void setCreePar(String creePar) { this.creePar = creePar; }
    public Instant getCreeLe() { return creeLe; }
    public void setCreeLe(Instant creeLe) { this.creeLe = creeLe; }

    @Override
    public String toString() {
        return "AgentPaquet{id=" + id + ", version=" + version + "}";
    }
}
