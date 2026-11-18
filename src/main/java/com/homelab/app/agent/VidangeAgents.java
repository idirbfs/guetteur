package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.Set;

/**
 * Vidange demandée par l'agent lui-même, à son arrêt ({@code systemctl stop/restart}, arrêt du service Windows) : message
 * {@code VIDANGE}, ou {@code vidange: true} dans le BONJOUR d'une reconnexion pendant l'arrêt. Même état que la vidange
 * d'une mise à jour ({@code agent.vidange_depuis}) : suspension posée (plus aucune remise) ; levée au retour de l'agent
 * (BONJOUR hors vidange) si aucune mise à jour n'est en cours et si l'agent doit rester actif. Spec arrêt propre §3.
 */
@Service
public class VidangeAgents {

    private static final Logger log = LoggerFactory.getLogger(VidangeAgents.class);
    private static final Set<MajEtat> EN_COURS =
            EnumSet.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);

    private final AgentRepository agents;
    private final ClockService horloge;
    private final AuditService audit;
    private final ApplicationEventPublisher evenements;
    private final PublicateurTempsReel tempsReel;

    public VidangeAgents(AgentRepository agents, ClockService horloge, AuditService audit,
                         ApplicationEventPublisher evenements, PublicateurTempsReel tempsReel) {
        this.agents = agents;
        this.horloge = horloge;
        this.audit = audit;
        this.evenements = evenements;
        this.tempsReel = tempsReel;
    }

    /** L'agent s'arrête et se vide : plus aucune remise. Sans effet si une vidange est déjà en cours. */
    public void parAgent(Long agentId) {
        Agent a = agents.findById(agentId).orElse(null);
        if (a == null) {
            return;
        }
        if (agents.commencerVidange(agentId, !a.isSuspendu(), horloge.now()) == 1) {
            log.info("Agent {} en vidange (arrêt de l'agent) : plus aucune remise", a.getNom());
            if (!a.isSuspendu()) {
                evenements.publishEvent(new AgentSuspensionChangee(agentId, true));
            }
            audit.record("DRAIN_AGENT", "agent " + a.getNom(), "agent", "vidange avant l'arrêt de l'agent « "
                    + a.getNom() + " »");
            tempsReel.publier(EvenementTempsReel.agent(agentId));
        }
    }

    /**
     * BONJOUR accepté : {@code enVidange} (reconnexion pendant l'arrêt) pose ou garde la vidange ; sinon, l'agent est de
     * retour et la vidange se termine, sauf mise à jour en cours (elle se termine à la réussite) ou agent à retirer
     * (désactivation, désinstallation : la suspension reste).
     */
    public void auBonjour(Long agentId, boolean enVidange) {
        if (enVidange) {
            parAgent(agentId);
            return;
        }
        Agent a = agents.findById(agentId).orElse(null);
        if (a == null || a.getVidangeDepuis() == null || EN_COURS.contains(a.getMajEtat())
                || !a.isActifSouhaite() || a.isDesinstallationDemandee()) {
            return;
        }
        if (agents.terminerVidange(agentId, true) == 1) {
            log.info("Agent {} de retour : vidange terminée", a.getNom());
            if (a.isSuspenduParVidange()) {
                evenements.publishEvent(new AgentSuspensionChangee(agentId, false));
            }
            tempsReel.publier(EvenementTempsReel.agent(agentId));
        }
    }
}
