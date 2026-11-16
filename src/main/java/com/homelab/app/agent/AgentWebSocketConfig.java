package com.homelab.app.agent;

import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.ServletWebSocketHandlerRegistry;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * Point d'entrée WebSocket des agents d'exécution, sous les deux préfixes du projet. Avec
 * {@code scheduler.agents.enabled=false}, il n'existe pas (aucune connexion possible) ; l'API de déclaration des agents
 * reste disponible.
 * Origine : pas d'en-tête {@code Origin} (client JDK de l'agent) ou même origine seulement (règle par défaut).
 */
@Configuration
@EnableWebSocket
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AgentWebSocketConfig implements WebSocketConfigurer {

    /** Routes de connexion des agents (aussi ouvertes dans {@code SecurityConfig} : authentification propre). */
    public static final String[] CHEMINS = {"/api/v1/agents/connexion", "/api/agents/connexion"};

    private final AgentRegistry registre;
    private final RemiseDesRuns remise;
    private final ResultatsAgent resultats;
    private final AgentRepository agents;
    private final SchedulerProperties proprietes;
    private final SupervisionSuperviseur majSuperviseur;

    public AgentWebSocketConfig(AgentRegistry registre, RemiseDesRuns remise, ResultatsAgent resultats,
                                AgentRepository agents, SchedulerProperties proprietes,
                                SupervisionSuperviseur majSuperviseur) {
        this.majSuperviseur = majSuperviseur;
        this.registre = registre;
        this.remise = remise;
        this.resultats = resultats;
        this.agents = agents;
        this.proprietes = proprietes;
    }

    /**
     * Le correspondant des routes WebSocket passe avant celui des contrôleurs : sinon {@code GET /api/v1/agents/{id}}
     * d'{@code AgentController} capterait {@code /api/v1/agents/connexion} (400, « connexion » n'est pas un nombre).
     * Ce correspondant ne connaît que les routes WebSocket : aucune autre route n'est concernée.
     */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        if (registry instanceof ServletWebSocketHandlerRegistry servlet) {
            servlet.setOrder(Ordered.HIGHEST_PRECEDENCE);
        }
        registry.addHandler(new AgentWebSocketHandler(registre, remise, resultats, proprietes, majSuperviseur), CHEMINS)
                .addInterceptors(new AuthentificationAgent(agents));
    }
}
