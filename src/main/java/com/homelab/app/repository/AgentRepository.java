package com.homelab.app.repository;

import com.homelab.app.domain.Agent;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AgentRepository extends JpaRepository<Agent, Long> {

    /** Authentification : l'agent est retrouvé par l'empreinte SHA-256 de son jeton, jamais par le jeton. */
    Optional<Agent> findByJetonEmpreinte(String jetonEmpreinte);

    Optional<Agent> findByNom(String nom);

    /** Verrou de ligne sur l'agent (SELECT ... FOR UPDATE) jusqu'à la fin de la transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Agent a where a.id = :id")
    Optional<Agent> lockById(@Param("id") Long id);

    /**
     * Session acceptée (BONJOUR) : informations annoncées, réplique et identifiant de la session, connexion et dernier
     * contact. Ciblée sur l'empreinte vue à la poignée de main : 0 ligne = agent supprimé ou jeton régénéré entre-temps.
     * La dernière connexion gagne ({@code session_id} écrasé) SAUF instance différente face à une session vivante :
     * la condition est dans l'UPDATE (atomique entre répliques), 0 ligne = agent inconnu OU conflit (à départager par
     * une relecture). {@code instanceComparee} vaut {@code instance} si non nulle, sinon {@code ""} (jamais égale à
     * une instance valide, 1 à 36 caractères) ; {@code sansInstance} court-circuite la comparaison. Aucune sentinelle
     * à caractère NUL (PostgreSQL le refuse dans un texte) et pas de {@code :p is null} sur un String (PostgreSQL ne
     * sait pas typer le paramètre nul).
     */
    @Transactional
    @Modifying
    @Query("update Agent a set a.version = :version, a.protocole = :protocole, a.hote = :hote, a.os = :os,"
           + " a.java = :java, a.repliqueConnectee = :replique, a.sessionId = :sessionId,"
           + " a.connecteDepuis = :maintenant, a.dernierContact = :maintenant, a.capacites = :capacites,"
           + " a.sessionInstance = :instance"
           + " where a.id = :id and a.jetonEmpreinte = :empreinte"
           + " and (:sansInstance = true or a.sessionInstance is null or a.sessionInstance = :instanceComparee"
           + " or a.repliqueConnectee is null or a.sessionId is null or a.dernierContact is null"
           + " or a.dernierContact < :seuilVivante)")
    int ouvrirSession(@Param("id") Long id, @Param("empreinte") String empreinte, @Param("version") String version,
                      @Param("protocole") int protocole, @Param("hote") String hote, @Param("os") String os,
                      @Param("java") String java, @Param("replique") String replique,
                      @Param("sessionId") String sessionId, @Param("maintenant") Instant maintenant,
                      @Param("capacites") String capacites, @Param("instance") String instance,
                      @Param("instanceComparee") String instanceComparee,
                      @Param("sansInstance") boolean sansInstance, @Param("seuilVivante") Instant seuilVivante);

    /** Refus d'une connexion concurrente : trace du refus, sans toucher à la session vivante. */
    @Transactional
    @Modifying
    @Query("update Agent a set a.connexionRefuseeLe = :maintenant, a.connexionRefuseeHote = :hote"
           + " where a.id = :id and a.jetonEmpreinte = :empreinte")
    int marquerConnexionRefusee(@Param("id") Long id, @Param("empreinte") String empreinte,
                                @Param("maintenant") Instant maintenant, @Param("hote") String hote);

    /** BONJOUR refusé (protocole incompatible) : seules les informations annoncées sont enregistrées (état INCOMPATIBLE). */
    @Transactional
    @Modifying
    @Query("update Agent a set a.version = :version, a.protocole = :protocole, a.hote = :hote, a.os = :os,"
           + " a.java = :java where a.id = :id and a.jetonEmpreinte = :empreinte")
    int enregistrerIncompatible(@Param("id") Long id, @Param("empreinte") String empreinte,
                                @Param("version") String version, @Param("protocole") int protocole,
                                @Param("hote") String hote, @Param("os") String os, @Param("java") String java);

    /**
     * Battement : dernier contact, seulement si l'agent existe, que son jeton n'a pas changé et que la session est
     * toujours la sienne. 0 ligne = la session doit être fermée (agent supprimé, jeton régénéré, connexion remplacée).
     */
    @Transactional
    @Modifying
    @Query("update Agent a set a.dernierContact = :maintenant"
           + " where a.id = :id and a.jetonEmpreinte = :empreinte and a.sessionId = :sessionId")
    int battement(@Param("id") Long id, @Param("empreinte") String empreinte, @Param("sessionId") String sessionId,
                  @Param("maintenant") Instant maintenant);

    /** Fin de session : hors ligne, seulement si la session enregistrée est encore celle-ci (pas une plus récente). */
    @Transactional
    @Modifying
    @Query("update Agent a set a.repliqueConnectee = null, a.sessionInstance = null where a.id = :id and a.sessionId = :sessionId")
    int fermerSession(@Param("id") Long id, @Param("sessionId") String sessionId);

    /** Versions annoncées par les agents déjà connectés (de quoi trouver la plus haute), sans charger les entités. */
    @Query("select a.version from Agent a where a.version is not null and a.desinstalle = false")
    List<String> versionsAnnoncees();

    /** Demande de mise à jour : version cible, état DEMANDEE, nouvel ordre (supervision). Ciblée : pas de réécriture de l'entité. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.versionCible = :version, a.majEtat = com.homelab.app.agent.MajEtat.DEMANDEE,"
           + " a.majMessage = null, a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant where a.id = :id")
    int demanderMiseAJour(@Param("id") Long id, @Param("version") String version,
                          @Param("maintenant") Instant maintenant);

    /** Annulation d'une demande non commencée (DEMANDEE) : retour à AUCUNE. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.versionCible = null, a.majEtat = com.homelab.app.agent.MajEtat.AUCUNE,"
           + " a.majMessage = null, a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant"
           + " where a.id = :id and a.majEtat = com.homelab.app.agent.MajEtat.DEMANDEE")
    int annulerMiseAJour(@Param("id") Long id, @Param("maintenant") Instant maintenant);

    /** Abandon d'une mise à jour commencée (opérateur) : ECHEC, nouvel ordre ; la version cible est conservée. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.majEtat = com.homelab.app.agent.MajEtat.ECHEC, a.majMessage = :message,"
           + " a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant where a.id = :id"
           + " and a.majEtat in (com.homelab.app.agent.MajEtat.TELECHARGEMENT,"
           + " com.homelab.app.agent.MajEtat.INSTALLATION, com.homelab.app.agent.MajEtat.VERIFICATION)")
    int abandonnerMiseAJour(@Param("id") Long id, @Param("message") String message,
                            @Param("maintenant") Instant maintenant);

    /** Demande de mise à jour du superviseur : version cible, DEMANDEE, nouvel ordre (colonnes propres à cette cible). */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurVersionCible = :version,"
           + " a.superviseurMajEtat = com.homelab.app.agent.MajEtat.DEMANDEE, a.superviseurMajMessage = null,"
           + " a.superviseurMajOrdreId = a.superviseurMajOrdreId + 1, a.superviseurMajModifieLe = :maintenant"
           + " where a.id = :id")
    int demanderMajSuperviseur(@Param("id") Long id, @Param("version") String version,
                               @Param("maintenant") Instant maintenant);

    /** Annulation d'une demande du superviseur non commencée (DEMANDEE). */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurVersionCible = null,"
           + " a.superviseurMajEtat = com.homelab.app.agent.MajEtat.AUCUNE, a.superviseurMajMessage = null,"
           + " a.superviseurMajOrdreId = a.superviseurMajOrdreId + 1, a.superviseurMajModifieLe = :maintenant"
           + " where a.id = :id and a.superviseurMajEtat = com.homelab.app.agent.MajEtat.DEMANDEE")
    int annulerMajSuperviseur(@Param("id") Long id, @Param("maintenant") Instant maintenant);

    /** Abandon d'une mise à jour commencée du superviseur : ECHEC, nouvel ordre. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurMajEtat = com.homelab.app.agent.MajEtat.ECHEC,"
           + " a.superviseurMajMessage = :message, a.superviseurMajOrdreId = a.superviseurMajOrdreId + 1,"
           + " a.superviseurMajModifieLe = :maintenant where a.id = :id"
           + " and a.superviseurMajEtat in (com.homelab.app.agent.MajEtat.TELECHARGEMENT,"
           + " com.homelab.app.agent.MajEtat.INSTALLATION, com.homelab.app.agent.MajEtat.VERIFICATION)")
    int abandonnerMajSuperviseur(@Param("id") Long id, @Param("message") String message,
                                 @Param("maintenant") Instant maintenant);

    /**
     * Avancement de la mise à jour du superviseur rapporté par l'agent : garde sur l'ordre courant
     * ({@code superviseur_maj_ordre_id}, pas {@code maj_ordre_id}) et sur les états de départ permis. 0 ligne =
     * rapport périmé ou transition impossible. N'incrémente jamais l'ordre.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurMajEtat = :etat, a.superviseurMajMessage = :message,"
           + " a.superviseurMajModifieLe = :maintenant"
           + " where a.id = :id and a.superviseurMajOrdreId = :ordre and a.superviseurMajEtat in :depart")
    int avancerMajSuperviseur(@Param("id") Long id, @Param("ordre") long ordre,
                              @Param("depart") java.util.Collection<com.homelab.app.agent.MajEtat> depart,
                              @Param("etat") com.homelab.app.agent.MajEtat etat, @Param("message") String message,
                              @Param("maintenant") Instant maintenant);

    /** Le superviseur annonce la version cible pendant l'installation ou la vérification : mise à jour réussie. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurMajEtat = com.homelab.app.agent.MajEtat.REUSSIE,"
           + " a.superviseurMajMessage = null, a.superviseurMajModifieLe = :maintenant"
           + " where a.id = :id and a.superviseurVersionCible = :version"
           + " and a.superviseurMajEtat in :depart")
    int reussirMajSuperviseur(@Param("id") Long id, @Param("version") String version,
                              @Param("depart") java.util.Collection<com.homelab.app.agent.MajEtat> depart,
                              @Param("maintenant") Instant maintenant);

    /** Réinstallation (jeton régénéré) : état de supervision remis à neuf, suspension levée ; incrémente l'ordre. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.desinstalle = false, a.desinstallationDemandee = false, a.supprimerDonnees = false,"
           + " a.actifSouhaite = true, a.suspendu = false, a.versionCible = null,"
           + " a.majEtat = com.homelab.app.agent.MajEtat.AUCUNE, a.majMessage = null,"
           + " a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant,"
           + " a.superviseurVersionCible = null, a.superviseurMajEtat = com.homelab.app.agent.MajEtat.AUCUNE,"
           + " a.superviseurMajMessage = null, a.superviseurMajOrdreId = a.superviseurMajOrdreId + 1"
           + " where a.id = :id")
    int reinitialiserSupervision(@Param("id") Long id, @Param("maintenant") Instant maintenant);

    /**
     * Début de vidange : suspension posée (plus aucune remise) ; {@code parVidange} dit si c'est la vidange qui l'a posée
     * (l'agent n'était pas déjà suspendu). Sans effet sur une vidange déjà en cours.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.suspendu = true, a.vidangeDepuis = :maintenant, a.suspenduParVidange = :parVidange"
           + " where a.id = :id and a.vidangeDepuis is null")
    int commencerVidange(@Param("id") Long id, @Param("parVidange") boolean parVidange,
                         @Param("maintenant") Instant maintenant);

    /** Fin de vidange : la suspension n'est levée que si la vidange l'avait posée et si {@code lever}. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.suspendu = case when :lever = true and a.suspenduParVidange = true then false"
           + " else a.suspendu end, a.vidangeDepuis = null, a.suspenduParVidange = false"
           + " where a.id = :id and a.vidangeDepuis is not null")
    int terminerVidange(@Param("id") Long id, @Param("lever") boolean lever);

    /** Pose la suspension seule (sans toucher aux autres colonnes). */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.suspendu = :suspendu where a.id = :id")
    int poserSuspension(@Param("id") Long id, @Param("suspendu") boolean suspendu);

    /** Désactivation voulue (ne touche pas à une désinstallation) ; incrémente l'ordre. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.actifSouhaite = false,"
           + " a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant where a.id = :id")
    int desactiver(@Param("id") Long id, @Param("maintenant") Instant maintenant);

    /** Désinstallation voulue, avec ou sans suppression des données ; incrémente l'ordre. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.actifSouhaite = false, a.desinstallationDemandee = true,"
           + " a.supprimerDonnees = :donnees, a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant"
           + " where a.id = :id")
    int desinstaller(@Param("id") Long id, @Param("donnees") boolean donnees, @Param("maintenant") Instant maintenant);

    /** Réactivation : rétablit l'activité voulue et annule une désinstallation demandée ; incrémente l'ordre. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.actifSouhaite = true, a.desinstallationDemandee = false,"
           + " a.supprimerDonnees = false, a.suspendu = case when :leverSuspension = true then false else a.suspendu end,"
           + " a.majOrdreId = a.majOrdreId + 1, a.majModifieLe = :maintenant where a.id = :id")
    int activer(@Param("id") Long id, @Param("leverSuspension") boolean leverSuspension,
                @Param("maintenant") Instant maintenant);

    /** Interrogation du superviseur : dernier contact et version, sans toucher aux autres colonnes. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurVersion = :version, a.superviseurDernierContact = :maintenant"
           + " where a.id = :id")
    int contactSuperviseur(@Param("id") Long id, @Param("version") String version,
                           @Param("maintenant") Instant maintenant);

    /**
     * Avancement de la mise à jour rapporté par le superviseur : vérifie l'ordre courant et que l'état actuel fait
     * partie des états de départ permis. 0 ligne = rapport périmé ou transition impossible.
     */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.majEtat = :etat, a.majMessage = :message, a.majModifieLe = :maintenant"
           + " where a.id = :id and a.majOrdreId = :ordre and a.majEtat in :depart")
    int avancerMiseAJour(@Param("id") Long id, @Param("ordre") long ordre,
                         @Param("depart") java.util.Collection<com.homelab.app.agent.MajEtat> depart,
                         @Param("etat") com.homelab.app.agent.MajEtat etat, @Param("message") String message,
                         @Param("maintenant") Instant maintenant);

    /** État du service rapporté (l'ordre doit être le courant). */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.superviseurServiceActif = :actif where a.id = :id and a.majOrdreId = :ordre")
    int poserServiceActif(@Param("id") Long id, @Param("ordre") long ordre, @Param("actif") boolean actif);

    /** Désinstallation exécutée (irréversible) : exige l'ordre courant et la désinstallation demandée. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.desinstalle = true, a.majModifieLe = :maintenant"
           + " where a.id = :id and a.majOrdreId = :ordre and a.desinstallationDemandee = true")
    int marquerDesinstalle(@Param("id") Long id, @Param("ordre") long ordre, @Param("maintenant") Instant maintenant);

    /** BONJOUR à la version cible pendant l'installation ou la vérification : mise à jour réussie. */
    @Transactional
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Agent a set a.majEtat = com.homelab.app.agent.MajEtat.REUSSIE, a.majMessage = null,"
           + " a.majModifieLe = :maintenant where a.id = :id and a.versionCible = :version"
           + " and a.majEtat in (com.homelab.app.agent.MajEtat.INSTALLATION,"
           + " com.homelab.app.agent.MajEtat.VERIFICATION)")
    int reussirMiseAJour(@Param("id") Long id, @Param("version") String version,
                         @Param("maintenant") Instant maintenant);
}
