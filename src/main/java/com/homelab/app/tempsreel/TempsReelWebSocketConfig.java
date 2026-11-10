package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import com.homelab.app.web.AppAuth;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
 * Enregistre le point d'entrée WebSocket sous les deux préfixes du projet. Avec
 * {@code scheduler.realtime.enabled=false} le point d'entrée n'existe pas (404).
 */
@Configuration
@EnableWebSocket
@ConditionalOnProperty(prefix = "scheduler.realtime", name = "enabled", havingValue = "true", matchIfMissing = true)
public class TempsReelWebSocketConfig implements WebSocketConfigurer {

    static final String[] CHEMINS = {"/api/v1/ws/events", "/api/ws/events"};

    private final ConcentrateurSessions concentrateur;
    private final AppAuth auth;
    private final TempsReelProperties proprietes;
    private final ClockService clock;
    private final RelaisOutbox outbox;

    public TempsReelWebSocketConfig(ConcentrateurSessions concentrateur, AppAuth auth,
                                    TempsReelProperties proprietes, ClockService clock, RelaisOutbox outbox) {
        this.concentrateur = concentrateur;
        this.auth = auth;
        this.proprietes = proprietes;
        this.clock = clock;
        this.outbox = outbox;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(new TempsReelWebSocketHandler(concentrateur, auth, proprietes, clock, outbox), CHEMINS)
                .addInterceptors(interception())
                .setAllowedOriginPatterns(proprietes.getAllowedOrigins().toArray(new String[0]));
    }

    /**
     * Filtre du jeton en paramètre : avant Spring Security (ordre {@code -100}), uniquement sur les deux routes
     * du canal. Voir {@link FiltreJetonWebSocket}.
     */
    @Bean
    FilterRegistrationBean<FiltreJetonWebSocket> filtreJetonWebSocket() {
        FilterRegistrationBean<FiltreJetonWebSocket> enregistrement = new FilterRegistrationBean<>(new FiltreJetonWebSocket());
        enregistrement.addUrlPatterns(CHEMINS);
        enregistrement.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return enregistrement;
    }

    /**
     * Avant la poignée de main : refuse en 503 au-delà du nombre maximal de sessions, et retient l'authentification
     * validée par la chaîne de sécurité (elle n'est plus accessible une fois la connexion promue en WebSocket).
     */
    private HandshakeInterceptor interception() {
        return new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                           WebSocketHandler handler, Map<String, Object> attributes) {
                if (concentrateur.nombre() >= proprietes.getMaxSessions()) {
                    response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
                    return false;
                }
                Authentication authentification = SecurityContextHolder.getContext().getAuthentication();
                if (authentification != null && authentification.isAuthenticated()
                        && !(authentification instanceof AnonymousAuthenticationToken)) {
                    attributes.put(TempsReelWebSocketHandler.ATTRIBUT_AUTHENTIFICATION, authentification);
                }
                return true;
            }

            @Override
            public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler handler, Exception exception) {
                // rien
            }
        };
    }
}
