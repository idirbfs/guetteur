package com.homelab.app.securite;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

@Entity
@Table(name = "utilisateur")
public class Utilisateur {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Claim {@code sub} du jeton. */
    @Column(nullable = false, unique = true)
    private String sujet;

    @Column(length = 128)
    private String identifiant;

    private String nom;

    private String email;

    @Column(name = "premiere_connexion", nullable = false)
    private Instant premiereConnexion;

    @Column(name = "derniere_connexion", nullable = false)
    private Instant derniereConnexion;

    @ManyToMany
    @JoinTable(name = "utilisateur_profil",
            joinColumns = @JoinColumn(name = "utilisateur_id"),
            inverseJoinColumns = @JoinColumn(name = "profil_id"))
    private Set<Profil> profils = new HashSet<>();

    public Utilisateur() {
    }

    public Long getId() {
        return id;
    }

    public String getSujet() {
        return sujet;
    }

    public void setSujet(String sujet) {
        this.sujet = sujet;
    }

    public String getIdentifiant() {
        return identifiant;
    }

    public void setIdentifiant(String identifiant) {
        this.identifiant = identifiant;
    }

    public String getNom() {
        return nom;
    }

    public void setNom(String nom) {
        this.nom = nom;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public Instant getPremiereConnexion() {
        return premiereConnexion;
    }

    public void setPremiereConnexion(Instant premiereConnexion) {
        this.premiereConnexion = premiereConnexion;
    }

    public Instant getDerniereConnexion() {
        return derniereConnexion;
    }

    public void setDerniereConnexion(Instant derniereConnexion) {
        this.derniereConnexion = derniereConnexion;
    }

    public Set<Profil> getProfils() {
        return profils;
    }
}
