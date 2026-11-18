package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.homelab.app.agent.MajEtat;
import jakarta.persistence.*;

import java.time.Instant;

/**
 * Agent d'exécution distant (connexion persistante vers le serveur). Ne porte JAMAIS le jeton : seule son empreinte
 * SHA-256 ({@code jetonEmpreinte}) est stockée. L'entité n'est pas faite pour être sérialisée telle quelle par l'API
 * (des vues dédiées la remplacent) ; l'empreinte reste exclue du JSON par précaution.
 */
@Entity
@Table(name = "agent")
public class Agent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 64)
    private String nom;

    @Column(length = 255)
    private String description;

    /** SHA-256 hexadécimal du jeton ; jamais le jeton. */
    @Column(name = "jeton_empreinte", nullable = false, unique = true, length = 64)
    private String jetonEmpreinte;

    @Column(nullable = false)
    private boolean suspendu = false;

    /** Vidange en cours avant une mise à jour, une désactivation ou une désinstallation (V36) ; écrite par UPDATE ciblé. */
    @Column(name = "vidange_depuis", insertable = false, updatable = false)
    private java.time.Instant vidangeDepuis;

    /** La suspension a été posée par la vidange : elle est levée quand la mise à jour se termine. */
    @Column(name = "suspendu_par_vidange", insertable = false, updatable = false)
    private boolean suspenduParVidange;

    @Column(name = "runs_max", nullable = false)
    private int runsMax = 10;

    /** Version du logiciel de l'agent (annoncée au BONJOUR) ; sans rapport avec un verrou optimiste. */
    @Column(length = 32)
    private String version;

    private Integer protocole;

    @Column(length = 255)
    private String hote;

    @Column(length = 128)
    private String os;

    @Column(length = 64)
    private String java;

    /** Identifiant de la réplique qui détient la session ; nul = hors ligne. */
    @Column(name = "replique_connectee", length = 128)
    private String repliqueConnectee;

    @Column(name = "session_id", length = 64)
    private String sessionId;

    @Column(name = "connecte_depuis")
    private Instant connecteDepuis;

    @Column(name = "dernier_contact")
    private Instant dernierContact;

    /** Version cible du superviseur (mise à jour pilotée par l'agent) ; nulle = aucune. */
    @Column(name = "superviseur_version_cible", length = 32)
    private String superviseurVersionCible;

    @Enumerated(EnumType.STRING)
    @Column(name = "superviseur_maj_etat", nullable = false, length = 16)
    private MajEtat superviseurMajEtat = MajEtat.AUCUNE;

    @Column(name = "superviseur_maj_message", length = 512)
    private String superviseurMajMessage;

    @Column(name = "superviseur_maj_ordre_id", nullable = false)
    private long superviseurMajOrdreId = 0;

    @Column(name = "superviseur_maj_modifie_le")
    private Instant superviseurMajModifieLe;

    /** Capacités déclarées par l'agent, séparées par des virgules ; nul = aucune. */
    @Column(name = "capacites", length = 255)
    private String capacites;

    /** Instance (installation) de l'agent qui détient la session courante ; nulle = session sans instance annoncée. */
    @Column(name = "session_instance", length = 36)
    private String sessionInstance;

    /** Dernier refus d'une connexion concurrente (autre instance face à une session vivante) ; nul = aucun. */
    @Column(name = "connexion_refusee_le")
    private Instant connexionRefuseeLe;

    /** Hôte annoncé dans le BONJOUR refusé en dernier. */
    @Column(name = "connexion_refusee_hote", length = 255)
    private String connexionRefuseeHote;

    /** Version cible demandée par l'opérateur (supervision) ; nulle = aucune. */
    @Column(name = "version_cible", length = 32)
    private String versionCible;

    @Column(name = "actif_souhaite", nullable = false)
    private boolean actifSouhaite = true;

    @Column(name = "desinstallation_demandee", nullable = false)
    private boolean desinstallationDemandee = false;

    /** Désinstallation demandée avec suppression des données (journal, configuration). */
    @Column(name = "desinstallation_supprimer_donnees", nullable = false)
    private boolean supprimerDonnees = false;

    @Column(nullable = false)
    private boolean desinstalle = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "maj_etat", nullable = false, length = 16)
    private MajEtat majEtat = MajEtat.AUCUNE;

    @Column(name = "maj_message", length = 512)
    private String majMessage;

    @Column(name = "maj_ordre_id", nullable = false)
    private long majOrdreId = 0;

    @Column(name = "maj_modifie_le")
    private Instant majModifieLe;

    @Column(name = "superviseur_version", length = 32)
    private String superviseurVersion;

    @Column(name = "superviseur_dernier_contact")
    private Instant superviseurDernierContact;

    /** Dernier état du service de l'agent rapporté par le superviseur ; nul = jamais rapporté. */
    @Column(name = "superviseur_service_actif")
    private Boolean superviseurServiceActif;

    @Column(name = "cree_le", nullable = false)
    private Instant creeLe;

    public Agent() {
    }

    @PrePersist
    void avantCreation() {
        if (creeLe == null) {
            creeLe = Instant.now();
        }
    }

    public Long getId() { return id; }
    public String getNom() { return nom; }
    public void setNom(String nom) { this.nom = nom; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    @JsonIgnore
    public String getJetonEmpreinte() { return jetonEmpreinte; }
    public void setJetonEmpreinte(String jetonEmpreinte) { this.jetonEmpreinte = jetonEmpreinte; }
    public boolean isSuspendu() { return suspendu; }
    public java.time.Instant getVidangeDepuis() { return vidangeDepuis; }
    public boolean isSuspenduParVidange() { return suspenduParVidange; }
    public void setSuspendu(boolean suspendu) { this.suspendu = suspendu; }
    public int getRunsMax() { return runsMax; }
    public void setRunsMax(int runsMax) { this.runsMax = runsMax; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public Integer getProtocole() { return protocole; }
    public void setProtocole(Integer protocole) { this.protocole = protocole; }
    public String getHote() { return hote; }
    public void setHote(String hote) { this.hote = hote; }
    public String getOs() { return os; }
    public void setOs(String os) { this.os = os; }
    public String getJava() { return java; }
    public void setJava(String java) { this.java = java; }
    public String getRepliqueConnectee() { return repliqueConnectee; }
    public void setRepliqueConnectee(String repliqueConnectee) { this.repliqueConnectee = repliqueConnectee; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public Instant getConnecteDepuis() { return connecteDepuis; }
    public void setConnecteDepuis(Instant connecteDepuis) { this.connecteDepuis = connecteDepuis; }
    public Instant getDernierContact() { return dernierContact; }
    public void setDernierContact(Instant dernierContact) { this.dernierContact = dernierContact; }
    public String getVersionCible() { return versionCible; }
    public void setVersionCible(String versionCible) { this.versionCible = versionCible; }
    public boolean isActifSouhaite() { return actifSouhaite; }
    public void setActifSouhaite(boolean actifSouhaite) { this.actifSouhaite = actifSouhaite; }
    public boolean isDesinstallationDemandee() { return desinstallationDemandee; }
    public void setDesinstallationDemandee(boolean v) { this.desinstallationDemandee = v; }
    public boolean isSupprimerDonnees() { return supprimerDonnees; }
    public void setSupprimerDonnees(boolean v) { this.supprimerDonnees = v; }
    public boolean isDesinstalle() { return desinstalle; }
    public void setDesinstalle(boolean desinstalle) { this.desinstalle = desinstalle; }
    public String getSuperviseurVersionCible() { return superviseurVersionCible; }
    public void setSuperviseurVersionCible(String v) { this.superviseurVersionCible = v; }
    public MajEtat getSuperviseurMajEtat() { return superviseurMajEtat; }
    public void setSuperviseurMajEtat(MajEtat v) { this.superviseurMajEtat = v; }
    public String getSuperviseurMajMessage() { return superviseurMajMessage; }
    public void setSuperviseurMajMessage(String v) { this.superviseurMajMessage = v; }
    public long getSuperviseurMajOrdreId() { return superviseurMajOrdreId; }
    public void setSuperviseurMajOrdreId(long v) { this.superviseurMajOrdreId = v; }
    public Instant getSuperviseurMajModifieLe() { return superviseurMajModifieLe; }
    public void setSuperviseurMajModifieLe(Instant v) { this.superviseurMajModifieLe = v; }
    public String getCapacites() { return capacites; }
    public void setCapacites(String capacites) { this.capacites = capacites; }
    public String getSessionInstance() { return sessionInstance; }
    public void setSessionInstance(String v) { this.sessionInstance = v; }
    public Instant getConnexionRefuseeLe() { return connexionRefuseeLe; }
    public void setConnexionRefuseeLe(Instant v) { this.connexionRefuseeLe = v; }
    public String getConnexionRefuseeHote() { return connexionRefuseeHote; }
    public void setConnexionRefuseeHote(String v) { this.connexionRefuseeHote = v; }

    /** Vrai si la liste de capacités (séparées par des virgules, éléments rognés) contient exactement ce nom. */
    public boolean aCapacite(String nom) {
        if (nom == null || capacites == null || capacites.isBlank()) return false;
        for (String c : capacites.split(",")) {
            if (c.trim().equals(nom)) return true;
        }
        return false;
    }
    public MajEtat getMajEtat() { return majEtat; }
    public void setMajEtat(MajEtat majEtat) { this.majEtat = majEtat; }
    public String getMajMessage() { return majMessage; }
    public void setMajMessage(String majMessage) { this.majMessage = majMessage; }
    public long getMajOrdreId() { return majOrdreId; }
    public void setMajOrdreId(long majOrdreId) { this.majOrdreId = majOrdreId; }
    public Instant getMajModifieLe() { return majModifieLe; }
    public void setMajModifieLe(Instant majModifieLe) { this.majModifieLe = majModifieLe; }
    public String getSuperviseurVersion() { return superviseurVersion; }
    public void setSuperviseurVersion(String superviseurVersion) { this.superviseurVersion = superviseurVersion; }
    public Instant getSuperviseurDernierContact() { return superviseurDernierContact; }
    public void setSuperviseurDernierContact(Instant v) { this.superviseurDernierContact = v; }
    public Boolean getSuperviseurServiceActif() { return superviseurServiceActif; }
    public void setSuperviseurServiceActif(Boolean v) { this.superviseurServiceActif = v; }
    public Instant getCreeLe() { return creeLe; }
    public void setCreeLe(Instant creeLe) { this.creeLe = creeLe; }

    @Override
    public String toString() {
        return "Agent{id=" + id + ", nom=" + nom + "}";
    }
}
