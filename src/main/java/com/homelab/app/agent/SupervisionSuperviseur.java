package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import com.homelab.app.agent.protocole.MessageAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

/**
 * Demandes de l'administrateur pour la cible SUPERVISEUR (spec §10) : miroir de {@link SupervisionAgents} sur les
 * colonnes {@code superviseur_*}, indépendant de la cible AGENT. Verrou de la ligne agent d'abord, UPDATE ciblés,
 * chaque changement incrémente {@code superviseur_maj_ordre_id}, audit {@code UPDATE_SUPERVISOR_VERSION} sans jeton.
 *
 * <p><b>Livraison de l'ordre</b> : aucun envoi ici (jamais d'envoi réseau dans la transaction). Le changement d'état
 * publie {@code AGENT_UPDATED} après commit ; ce même événement (outbox {@code realtime_event} pour l'autre réplique)
 * réveille {@link LivraisonMajSuperviseur} sur la réplique qui tient la session de l'agent, qui envoie l'ordre.
 */
@Service
public class SupervisionSuperviseur {

    static final int MESSAGE_MAX = 512;
    private static final Logger log = LoggerFactory.getLogger(SupervisionSuperviseur.class);
    private static final Set<MajEtat> EN_COURS =
            EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);
    private static final Set<MajEtat> COMMENCEE =
            EnumSet.of(MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);

    private final AgentService agentService;
    private final AgentRepository agents;
    private final AgentPaquetRepository paquets;
    private final AuditService audit;
    private final ClockService horloge;
    /**
     * Une mise à jour commencée sans nouveau rapport depuis cette durée peut être abandonnée par l'opérateur
     * ({@code scheduler.agents.maj-abandon-minutes}, 15 min par défaut).
     */
    private final Duration abandonApres;
    private final PublicateurTempsReel tempsReel;

    public SupervisionSuperviseur(AgentService agentService, AgentRepository agents, AgentPaquetRepository paquets,
                                  AuditService audit, ClockService horloge, PublicateurTempsReel tempsReel,
                                  com.homelab.app.scheduler.SchedulerProperties proprietes) {
        this.agentService = agentService;
        this.agents = agents;
        this.paquets = paquets;
        this.audit = audit;
        this.horloge = horloge;
        this.abandonApres = Duration.ofMinutes(proprietes.getAgents().getMajAbandonMinutes());
        this.tempsReel = tempsReel;
    }

    @Transactional
    public Agent demanderMiseAJour(Long agentId, String version, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (version == null || paquets.findByVersion(version).isEmpty()) {
            throw new ResourceNotFoundException("Version de l'agent introuvable : " + version);
        }
        if (!agentService.enLigne(a)) {
            throw new ConflictException("Agent « " + a.getNom() + " » hors ligne : mise à jour du superviseur impossible");
        }
        if (!a.aCapacite(AgentRegistry.CAPACITE_MAJ_SUPERVISEUR)) {
            throw new ConflictException("L'agent « " + a.getNom() + " » ne sait pas mettre à jour son superviseur : "
                    + "mettre d'abord l'agent à jour");
        }
        if (a.isDesinstallationDemandee() || a.isDesinstalle()) {
            throw new ConflictException("Désinstallation demandée : mise à jour impossible");
        }
        if (!a.isActifSouhaite()) {
            throw new ConflictException("Agent désactivé : réactivez-le (activer) avant de demander une mise à jour");
        }
        MajEtat etat = a.getSuperviseurMajEtat();
        if (EN_COURS.contains(a.getMajEtat())) {
            throw new ConflictException("Une mise à jour de l'autre service est en cours (agent : " + a.getMajEtat()
                    + ") : jamais deux services remplacés en même temps");
        }
        if (COMMENCEE.contains(etat)) {
            throw new ConflictException("Une mise à jour du superviseur est déjà en cours (" + etat + ")");
        }
        if (etat == MajEtat.DEMANDEE && version.equals(a.getSuperviseurVersionCible())) {
            return a; // même demande : rien à changer, ni ordre, ni audit
        }
        agents.demanderMajSuperviseur(agentId, version, horloge.now());
        audit.record("UPDATE_SUPERVISOR_VERSION", cible(a), who,
                "mise à jour du superviseur de l'agent « " + a.getNom() + " » demandée vers la version " + version);
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    @Transactional
    public Agent annuler(Long agentId, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (a.getSuperviseurMajEtat() != MajEtat.DEMANDEE) {
            throw new ConflictException("Aucune demande de mise à jour du superviseur à annuler (état "
                    + a.getSuperviseurMajEtat() + ")");
        }
        agents.annulerMajSuperviseur(agentId, horloge.now());
        audit.record("UPDATE_SUPERVISOR_VERSION", cible(a), who,
                "demande de mise à jour du superviseur de l'agent « " + a.getNom() + " » annulée");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    @Transactional
    public Agent abandonner(Long agentId, String who) {
        Agent a = agentService.verrouiller(agentId);
        if (!COMMENCEE.contains(a.getSuperviseurMajEtat())) {
            throw new ConflictException("Aucune mise à jour du superviseur commencée à abandonner (état "
                    + a.getSuperviseurMajEtat() + ")");
        }
        Instant dernier = a.getSuperviseurMajModifieLe();
        boolean perimee = dernier == null || dernier.isBefore(horloge.now().minus(abandonApres));
        if (agentService.enLigne(a) && !perimee) {
            throw new ConflictException("L'agent « " + a.getNom() + " » est en ligne et la mise à jour du superviseur "
                    + "a progressé il y a moins de 15 minutes : abandon refusé");
        }
        agents.abandonnerMajSuperviseur(agentId, "abandonnée par " + who, horloge.now());
        audit.record("UPDATE_SUPERVISOR_VERSION", cible(a), who,
                "mise à jour du superviseur de l'agent « " + a.getNom() + " » abandonnée (état "
                        + a.getSuperviseurMajEtat() + ")");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
        return agents.findById(agentId).orElseThrow();
    }

    /**
     * Rapport de l'agent sur la mise à jour de son superviseur. L'identité est celle de la session authentifiée, jamais
     * celle du message. Chaque transition est un UPDATE conditionnel sur l'ordre courant et l'état de départ ; un
     * rapport périmé ou impossible est ignoré (journal debug) sans rien changer ni lever d'exception. Pas de
     * transaction englobante ni verrou de ligne par conception (UPDATE conditionnel unique, contrairement aux chemins
     * d'administration). L'audit et l'événement n'ont lieu que si l'état change ; la répétition de la même étape
     * rafraîchit seulement la date (et le message) en silence. L'événement temps réel n'est publié qu'après le commit de l'UPDATE.
     */
    public void rapporter(Long agentIdDeLaSession, MessageAgent.RapportMajSuperviseur r) {
        if (agentIdDeLaSession == null || r == null) {
            return;
        }
        try {
            appliquer(agentIdDeLaSession, r);
        } catch (RuntimeException e) {
            log.warn("Rapport de mise à jour du superviseur de l'agent {} non appliqué : {}", agentIdDeLaSession,
                    e.getClass().getSimpleName());
        }
    }

    private void appliquer(Long agentId, MessageAgent.RapportMajSuperviseur r) {
        long ordre = r.ordreId();
        String message = r.message() == null ? null
                : (r.message().length() <= MESSAGE_MAX ? r.message() : r.message().substring(0, MESSAGE_MAX));
        MajEtat etat = switch (r.etape()) {
            case TELECHARGEMENT -> MajEtat.TELECHARGEMENT;
            case INSTALLATION -> MajEtat.INSTALLATION;
            case VERIFICATION -> MajEtat.VERIFICATION;
            case ECHEC -> MajEtat.ECHEC;
        };
        boolean change = switch (r.etape()) {
            case TELECHARGEMENT -> avancer(agentId, ordre, EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT),
                    MajEtat.TELECHARGEMENT, message);
            case INSTALLATION -> avancer(agentId, ordre,
                    EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION),
                    MajEtat.INSTALLATION, message);
            // VERIFICATION reçue en REUSSIE (même ordre) : acceptée sans changement, faute de départ valide
            case VERIFICATION -> avancer(agentId, ordre, EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT,
                    MajEtat.INSTALLATION, MajEtat.VERIFICATION), MajEtat.VERIFICATION, message);
            // le verdict local de l'agent l'emporte, même après REUSSIE posée par l'annonce de version
            case ECHEC -> avancer(agentId, ordre, EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT,
                    MajEtat.INSTALLATION, MajEtat.VERIFICATION, MajEtat.REUSSIE), MajEtat.ECHEC, message);
        };
        if (!change) {
            // même étape répétée : date et message rafraîchis, sans audit ni événement
            if (agents.avancerMajSuperviseur(agentId, ordre, EnumSet.of(etat), etat, message, horloge.now()) == 1) {
                return;
            }
            log.debug("Rapport {} (ordre {}) de l'agent {} ignoré : ordre périmé ou transition impossible",
                    r.etape(), ordre, agentId);
            return;
        }
        String nom = agents.findById(agentId).map(Agent::getNom).orElse(String.valueOf(agentId));
        audit.record("UPDATE_SUPERVISOR_REPORT", "agent " + nom, "agent:" + nom,
                "étape " + r.etape() + " (ordre " + ordre + ")");
        tempsReel.publier(EvenementTempsReel.agent(agentId));
    }

    private boolean avancer(Long agentId, long ordre, Set<MajEtat> depart, MajEtat etat, String message) {
        Set<MajEtat> changeant = EnumSet.copyOf(depart);
        changeant.remove(etat); // l'état voulu lui-même n'est pas un changement d'état
        return agents.avancerMajSuperviseur(agentId, ordre, changeant, etat, message, horloge.now()) == 1;
    }

    private static String cible(Agent a) {
        return "agent " + a.getNom();
    }
}
