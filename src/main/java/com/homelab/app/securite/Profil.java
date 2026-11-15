package com.homelab.app.securite;

import jakarta.persistence.*;

import java.util.HashSet;
import java.util.Set;

@Entity
@Table(name = "profil")
public class Profil {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String code;

    @Column(nullable = false, length = 128)
    private String libelle;

    @Column(columnDefinition = "text")
    private String description;

    @Column(nullable = false)
    private boolean systeme;

    @Enumerated(EnumType.STRING)
    @Column(name = "inclusion_auto", nullable = false, length = 16)
    private InclusionAuto inclusionAuto = InclusionAuto.AUCUNE;

    @ManyToMany
    @JoinTable(name = "profil_droit",
            joinColumns = @JoinColumn(name = "profil_id"),
            inverseJoinColumns = @JoinColumn(name = "droit_id"))
    private Set<Droit> droits = new HashSet<>();

    public Profil() {
    }

    public Long getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getLibelle() {
        return libelle;
    }

    public void setLibelle(String libelle) {
        this.libelle = libelle;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public boolean isSysteme() {
        return systeme;
    }

    public void setSysteme(boolean systeme) {
        this.systeme = systeme;
    }

    public InclusionAuto getInclusionAuto() {
        return inclusionAuto;
    }

    public void setInclusionAuto(InclusionAuto inclusionAuto) {
        this.inclusionAuto = inclusionAuto;
    }

    public Set<Droit> getDroits() {
        return droits;
    }
}
