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

    static final Duration ABANDON_APRES = Duration.ofMinutes(15);
    private static final Set<MajEtat> COMMENCEE =
            EnumSet.of(MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);

    private final AgentService agentService;
    private final AgentRepository agents;
    private final AgentPaquetRepository paquets;
    private final AuditService audit;
    private final ClockService horloge;
    private final PublicateurTempsReel tempsReel;

    public SupervisionSuperviseur(AgentService agentService, AgentRepository agents, AgentPaquetRepository paquets,
                                  AuditService audit, ClockService horloge, PublicateurTempsReel tempsReel) {
        this.agentService = agentService;
        this.agents = agents;
        this.paquets = paquets;
        this.audit = audit;
        this.horloge = horloge;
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
        MajEtat etat = a.getSuperviseurMajEtat();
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
        boolean perimee = dernier == null || dernier.isBefore(horloge.now().minus(ABANDON_APRES));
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

    private static String cible(Agent a) {
        return "agent " + a.getNom();
    }
}
