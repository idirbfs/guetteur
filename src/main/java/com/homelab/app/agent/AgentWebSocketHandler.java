package com.homelab.app.agent;

import com.homelab.app.agent.protocole.CodecMessages;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.scheduler.SchedulerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * Point d'entrée WebSocket des agents ({@code /api/v1/agents/connexion} et {@code /api/agents/connexion}), après
 * {@link AuthentificationAgent}. Lit chaque message par {@link CodecMessages} et l'aiguille :
 * {@code BONJOUR} (accueil ou refus, puis remise des runs), {@code BATTEMENT} (dernier contact) ; tout autre type passe
 * par {@link #autreMessage}, point unique où brancher la suite du protocole (RECU, DEMARRE, FINI).
 *
 * <p>Avant le BONJOUR accepté, seul un BONJOUR est pris en compte : les autres messages sont ignorés et n'entretiennent
 * pas la session (fermée sans BONJOUR dans le délai, voir {@link AgentRegistry#fermerLesSessionsMuettes}).
 *
 * <p>Un message illisible est ignoré (journalisé SANS son contenu, qui peut porter des secrets) et la session reste
 * ouverte : un {@code FINI} mal formé ne doit pas couper la connexion. Aucun journal ne contient de jeton, d'empreinte,
 * d'URL ni de contenu de message.
 */
public class AgentWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(AgentWebSocketHandler.class);

    /**
     * Taille maximale d'un message reçu (caractères) : un BONJOUR rejoue des résultats dont chaque sortie peut
     * atteindre 24 000 caractères.
     */
    static final int TAILLE_MAX_MESSAGE = 1024 * 1024;
    /** Délai maximal d'un envoi vers un agent qui n'avale plus ; au-delà la session est fermée. */
    static final int DELAI_ENVOI_MS = 10_000;
    /** Volume maximal en attente d'envoi pour une session ; au-delà la session est fermée. */
    static final int TAMPON_ENVOI_OCTETS = 1024 * 1024;

    private final AgentRegistry registre;
    private final RemiseDesRuns remise;
    private final ResultatsAgent resultats;
    private final SchedulerProperties.Agents proprietes;
    private final SupervisionSuperviseur majSuperviseur;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private VidangeAgents vidangeAgents;

    public AgentWebSocketHandler(AgentRegistry registre, RemiseDesRuns remise, ResultatsAgent resultats,
                                 SchedulerProperties proprietes, SupervisionSuperviseur majSuperviseur) {
        this.majSuperviseur = majSuperviseur;
        this.registre = registre;
        this.remise = remise;
        this.resultats = resultats;
        this.proprietes = proprietes.getAgents();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) {
        Long agentId = (Long) ws.getAttributes().get(AuthentificationAgent.ATTRIBUT_AGENT_ID);
        String empreinte = (String) ws.getAttributes().get(AuthentificationAgent.ATTRIBUT_EMPREINTE);
        if (agentId == null || empreinte == null) { // poignée de main non authentifiée : ne doit pas arriver
            try {
                ws.close(CloseStatus.POLICY_VIOLATION.withReason("authentification requise"));
            } catch (Exception ignore) {
                // déjà fermée
            }
            return;
        }
        ws.setTextMessageSizeLimit(TAILLE_MAX_MESSAGE);
        WebSocketSession serialisee = new ConcurrentWebSocketSessionDecorator(ws, DELAI_ENVOI_MS, TAMPON_ENVOI_OCTETS);
        registre.ouvrir(new SessionAgent(serialisee, agentId, empreinte));
        log.debug("Connexion {} de l'agent {} ouverte, BONJOUR attendu", ws.getId(), agentId);
    }

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage texte) {
        SessionAgent s = registre.connexion(ws.getId());
        if (s == null) {
            return;
        }
        MessageAgent message;
        try {
            message = CodecMessages.lire(texte.getPayload());
        } catch (CodecMessages.MessageInvalide e) {
            // le texte de MessageInvalide ne cite jamais de valeur reçue (seulement le type et le nom du champ)
            log.warn("Message illisible de l'agent {} ignoré : {}", s.agentId(), e.getMessage());
            return;
        }
        if (!s.estAccueillie() && !(message instanceof MessageAgent.Bonjour)) {
            log.debug("Message {} de l'agent {} avant son BONJOUR : ignoré", message.getClass().getSimpleName(),
                    s.agentId());
            return;
        }
        switch (message) {
            case MessageAgent.Bonjour b -> bonjour(s, b);
            case MessageAgent.Battement b -> registre.battement(s, b.ts());
            default -> autreMessage(s, message);
        }
    }

    private void bonjour(SessionAgent s, MessageAgent.Bonjour b) {
        if (s.estAccueillie()) {
            log.debug("BONJOUR répété de l'agent {} ignoré", s.agentId());
            return;
        }
        if (b.protocole() != proprietes.getProtocole()) {
            registre.refuser(s, b);
        } else {
            registre.accueillir(s, b);
        }
    }

    /**
     * Messages autres que BONJOUR et BATTEMENT (RECU, DEMARRE, FINI, ou un type qu'un agent n'a pas à envoyer) :
     * point d'extension de la suite du protocole, appelé seulement pour une session accueillie. {@code RECU} : accusé
     * de remise ({@code recu_le}) ; {@code DEMARRE} : début et PID du run ; {@code FINI} : résultat appliqué puis
     * {@code ACQUITTE} ; les autres sont ignorés. Une erreur de base pendant un {@code FINI} remonte (pas
     * d'acquittement, session fermée) : l'agent rejouera le résultat à la reconnexion.
     */
    void autreMessage(SessionAgent s, MessageAgent message) {
        switch (message) {
            case MessageAgent.Recu r -> remise.recu(s.agentId(), r.lancementId());
            case MessageAgent.Demarre d -> resultats.demarrage(s.agentId(), d);
            case MessageAgent.Fini f -> resultats.appliquer(s.agentId(), f);
            case MessageAgent.RapportMajSuperviseur r -> rapportMajSuperviseur(s, r);
            case MessageAgent.Vidange v -> {
                if (vidangeAgents != null) {
                    vidangeAgents.parAgent(s.agentId()); // l'identité est celle de la session
                }
            }
            default -> log.debug("Message {} de l'agent {} ignoré", message.getClass().getSimpleName(), s.agentId());
        }
    }

    /** Rapport de mise à jour du superviseur : l'identité est celle de la session, jamais celle du message. */
    void rapportMajSuperviseur(SessionAgent s, MessageAgent.RapportMajSuperviseur r) {
        log.debug("RAPPORT_MAJ_SUPERVISEUR de l'agent {} (ordre {}, étape {}) reçu", s.agentId(), r.ordreId(),
                r.etape());
        majSuperviseur.rapporter(s.agentId(), r);
    }

    @Override
    public void handleTransportError(WebSocketSession ws, Throwable exception) {
        // la classe seule : le message d'une exception réseau peut citer une adresse
        log.debug("Erreur de transport sur la connexion d'agent {} : {}", ws.getId(),
                exception.getClass().getSimpleName());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        registre.terminer(ws.getId());
        log.debug("Connexion d'agent {} fermée (code {})", ws.getId(), status.getCode());
    }
}
