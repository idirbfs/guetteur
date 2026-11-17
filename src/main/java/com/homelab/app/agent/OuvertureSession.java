package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;

import java.time.Instant;
import java.util.Optional;

/**
 * Ouverture de la session d'un agent (BONJOUR) : l'UPDATE conditionnel de
 * {@link AgentRepository#ouvrirSession} décide ; sur 0 ligne, une relecture départage « agent supprimé / jeton
 * révoqué » d'un conflit d'instance. Si la session vivante qui bloquait s'est fermée entre l'UPDATE et la relecture,
 * l'UPDATE est retenté une seule fois avant de refuser.
 */
final class OuvertureSession {

    enum Type { OUVERTE, CONFLIT, INCONNU }

    /** Issue ; {@code relu} n'est renseigné que pour un {@link Type#CONFLIT}. */
    record Issue(Type type, Agent relu) {
    }

    /** Paramètres du BONJOUR ; {@code instance} nulle = agent sans instance annoncée. */
    record Demande(Long id, String empreinte, String version, int protocole, String hote, String os, String java,
                   String replique, String sessionId, Instant maintenant, String capacites, String instance,
                   Instant seuilVivante) {
    }

    private final AgentRepository agents;

    OuvertureSession(AgentRepository agents) {
        this.agents = agents;
    }

    Issue ouvrir(Demande d) {
        for (int tentative = 0; ; tentative++) {
            if (essayer(d) > 0) {
                return new Issue(Type.OUVERTE, null);
            }
            Optional<Agent> relu = agents.findById(d.id());
            if (relu.isEmpty() || !d.empreinte().equals(relu.get().getJetonEmpreinte())) {
                return new Issue(Type.INCONNU, null);
            }
            if (tentative > 0 || sessionVivanteAutreInstance(relu.get(), d)) {
                return new Issue(Type.CONFLIT, relu.get());
            }
            // la session vivante s'est fermée entre l'UPDATE et la relecture : un seul nouvel essai
        }
    }

    private int essayer(Demande d) {
        // Sans instance : rien n'est comparé ; la valeur "" ne correspond à aucune instance valide ({1,36} caractères)
        // et reste un texte sûr pour PostgreSQL (le caractère NUL y est refusé).
        return agents.ouvrirSession(d.id(), d.empreinte(), d.version(), d.protocole(), d.hote(), d.os(), d.java(),
                d.replique(), d.sessionId(), d.maintenant(), d.capacites(), d.instance(),
                d.instance() != null ? d.instance() : "", d.instance() == null, d.seuilVivante());
    }

    /** Même condition que l'UPDATE, côté relecture : session complète, contact récent, autre instance. */
    private static boolean sessionVivanteAutreInstance(Agent a, Demande d) {
        return d.instance() != null && a.getSessionInstance() != null
                && !a.getSessionInstance().equals(d.instance())
                && a.getRepliqueConnectee() != null && a.getSessionId() != null && a.getDernierContact() != null
                && !a.getDernierContact().isBefore(d.seuilVivante());
    }
}
