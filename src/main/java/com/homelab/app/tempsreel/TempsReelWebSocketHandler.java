package com.homelab.app.tempsreel;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.web.AppAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/**
 * Point d'entrée WebSocket texte ({@code /api/v1/ws/events} et {@code /api/ws/events}) : HELLO à la connexion,
 * {@code subscribe} (remplace l'abonnement) et {@code ping} (répond PONG). Tout message invalide ou inconnu est
 * ignoré : le contrat ne définit pas de trame d'erreur et un client plus récent peut parler un dialecte plus riche.
 * Aucun journal ne contient d'URL, de jeton, de nom d'utilisateur ni de contenu de message.
 */
public class TempsReelWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TempsReelWebSocketHandler.class);

    /** Clé d'attribut de session : l'authentification vue à la poignée de main. */
    static final String ATTRIBUT_AUTHENTIFICATION = "tempsreel.authentification";

    static final int TAILLE_MAX_MESSAGE = 16 * 1024;
    static final int NB_MAX_CHAINES = 1000;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TextMessage PONG = new TextMessage("{\"type\":\"PONG\"}");
    private static final String PROPRIETE_DELAI_ENVOI_TOMCAT = "org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT";

    private final ConcentrateurSessions concentrateur;
    private final AppAuth auth;
    private final TempsReelProperties proprietes;
    private final ClockService clock;
    private final RelaisOutbox outbox;

    public TempsReelWebSocketHandler(ConcentrateurSessions concentrateur, AppAuth auth,
                                     TempsReelProperties proprietes, ClockService clock, RelaisOutbox outbox) {
        this.concentrateur = concentrateur;
        this.auth = auth;
        this.proprietes = proprietes;
        this.clock = clock;
        this.outbox = outbox;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession ws) throws IOException {
        Authentication authentification = (Authentication) ws.getAttributes().get(ATTRIBUT_AUTHENTIFICATION);
        if (auth.isEnabled() && authentification == null) {
            ws.close(CloseStatus.POLICY_VIOLATION.withReason("authentification requise"));
            return;
        }
        ws.setTextMessageSizeLimit(TAILLE_MAX_MESSAGE);
        bornerLeDelaiDEnvoi(ws);

        // version lue AVANT les droits : un changement survenu entre les deux ferme la session au prochain battement
        long version = concentrateur.versionSecurite();
        SessionTempsReel session = new SessionTempsReel(ws.getId(), canal(ws),
                auth.applicationsLisibles(authentification, TypeDroit.PRODUCTION),
                auth.possedeGlobal(authentification, TypeDroit.AGENT, ActionDroit.READ), authentification, version,
                echeanceDuJeton(authentification), proprietes.getSessionQueueSize(),
                concentrateur.executeurEnvoi(), concentrateur::echecSession);
        // HELLO d'abord : la file est ordonnée, aucun événement ne peut le précéder
        session.offrir(new TextMessage("{\"type\":\"HELLO\",\"serverTime\":\"" + clock.now() + "\"}"));
        outbox.initialiser(); // le premier client de cette réplique ne reçoit que ce qui suit sa connexion
        concentrateur.enregistrer(session);
        log.debug("Client temps réel {} connecté ({} au total)", ws.getId(), concentrateur.nombre());
    }

    @Override
    protected void handleTextMessage(WebSocketSession ws, TextMessage message) {
        SessionTempsReel session = concentrateur.session(ws.getId());
        if (session == null) {
            return;
        }
        session.signeDeVie();
        JsonNode corps;
        try {
            corps = JSON.readTree(message.getPayload());
        } catch (IOException e) {
            return; // illisible : ignoré
        }
        if (corps == null || !corps.isObject() || !corps.hasNonNull("action") || !corps.get("action").isTextual()) {
            return;
        }
        switch (corps.get("action").asText()) {
            case "ping" -> session.offrir(PONG);
            case "subscribe" -> abonner(session, corps.get("chainIds"));
            default -> {
                // action inconnue : ignorée (compatibilité ascendante)
            }
        }
    }

    /** {@code chainIds} absent, nul ou vide = toutes les chaînes ; tout autre contenu invalide : message ignoré. */
    private void abonner(SessionTempsReel session, JsonNode chainIds) {
        if (chainIds == null || chainIds.isNull()) {
            session.abonner(null);
            return;
        }
        if (!chainIds.isArray() || chainIds.size() > NB_MAX_CHAINES) {
            return;
        }
        Set<Long> ids = new HashSet<>();
        for (JsonNode element : chainIds) {
            if (!element.isIntegralNumber() || !element.canConvertToLong()) {
                return;
            }
            ids.add(element.asLong());
        }
        session.abonner(ids);
    }

    @Override
    protected void handlePongMessage(WebSocketSession ws, PongMessage message) {
        SessionTempsReel session = concentrateur.session(ws.getId());
        if (session != null) {
            session.signeDeVie();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession ws, Throwable exception) {
        // la classe seule : le message d'une exception réseau peut citer une adresse
        log.debug("Erreur de transport temps réel sur {} : {}", ws.getId(), exception.getClass().getSimpleName());
        concentrateur.retirer(ws.getId());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession ws, CloseStatus status) {
        concentrateur.retirer(ws.getId());
        log.debug("Client temps réel {} déconnecté (code {})", ws.getId(), status.getCode());
    }

    private SessionTempsReel.Canal canal(WebSocketSession ws) {
        return new SessionTempsReel.Canal() {
            @Override
            public void envoyer(WebSocketMessage<?> message) throws IOException {
                ws.sendMessage(message);
            }

            @Override
            public void fermer(CloseStatus statut) throws IOException {
                ws.close(statut);
            }
        };
    }

    /** Borne la durée d'un envoi bloquant vers un client qui n'avale plus (propriété de session Tomcat). */
    private void bornerLeDelaiDEnvoi(WebSocketSession ws) {
        try {
            if (ws instanceof NativeWebSocketSession natif) {
                jakarta.websocket.Session tomcat = natif.getNativeSession(jakarta.websocket.Session.class);
                if (tomcat != null) {
                    tomcat.getUserProperties().put(PROPRIETE_DELAI_ENVOI_TOMCAT, proprietes.getSendTimeoutMs());
                }
            }
        } catch (RuntimeException e) {
            log.debug("Délai d'envoi par défaut conservé ({})", e.getClass().getSimpleName());
        }
    }

    /** Échéance du jeton OIDC (claim {@code exp}) ; {@code null} sans jeton (sécurité désactivée). */
    private static Instant echeanceDuJeton(Authentication authentification) {
        if (authentification instanceof JwtAuthenticationToken jwt) {
            return jwt.getToken().getExpiresAt();
        }
        return null;
    }
}
