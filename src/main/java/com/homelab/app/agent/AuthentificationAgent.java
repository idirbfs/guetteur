package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;
import java.util.Optional;

/**
 * Authentification d'un agent à la poignée de main WebSocket : en-tête {@code Authorization: Bearer <jeton>}, agent
 * retrouvé par l'empreinte SHA-256 du jeton ({@link Jetons#empreinte}), jamais par le jeton. En-tête absent ou mal
 * formé, jeton inconnu (agent supprimé, jeton régénéré) : refus 401, sans corps. L'authentification OIDC ne s'applique
 * pas à cette route ({@code SecurityConfig}). Le jeton n'est ni conservé ni journalisé ; seuls l'identifiant de
 * l'agent et l'empreinte vue ici (pour les UPDATE ciblés de la session) passent dans les attributs de session.
 */
public class AuthentificationAgent implements HandshakeInterceptor {

    /** Attribut de session : identifiant de l'agent authentifié ({@link Long}). */
    static final String ATTRIBUT_AGENT_ID = "agent.id";
    /** Attribut de session : empreinte du jeton présenté ({@link String}), jamais journalisée. */
    static final String ATTRIBUT_EMPREINTE = "agent.empreinte";

    private static final String PREFIXE = "Bearer ";

    private final AgentRepository agents;

    public AuthentificationAgent(AgentRepository agents) {
        this.agents = agents;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                   Map<String, Object> attributes) {
        Optional<Agent> agent = jeton(request.getHeaders().get(HttpHeaders.AUTHORIZATION))
                .map(Jetons::empreinte)
                .flatMap(agents::findByJetonEmpreinte);
        if (agent.isEmpty()) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            response.getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return false;
        }
        attributes.put(ATTRIBUT_AGENT_ID, agent.get().getId());
        attributes.put(ATTRIBUT_EMPREINTE, agent.get().getJetonEmpreinte());
        return true;
    }

    /** Le jeton d'un unique en-tête {@code Authorization: Bearer …} non vide ; vide sinon (en-tête répété compris). */
    private static Optional<String> jeton(java.util.List<String> entetes) {
        if (entetes == null || entetes.size() != 1) {
            return Optional.empty();
        }
        String valeur = entetes.get(0);
        if (valeur == null || !valeur.regionMatches(true, 0, PREFIXE, 0, PREFIXE.length())) {
            return Optional.empty();
        }
        String jeton = valeur.substring(PREFIXE.length()).strip();
        return jeton.isEmpty() ? Optional.empty() : Optional.of(jeton);
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                               Exception exception) {
        // rien
    }
}
