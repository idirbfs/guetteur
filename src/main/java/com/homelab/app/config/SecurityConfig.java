package com.homelab.app.config;

import com.homelab.app.agent.AgentWebSocketConfig;
import com.homelab.app.scheduler.SchedulerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.web.SecurityFilterChain;

import java.util.Set;

@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, SchedulerProperties properties) throws Exception {
        boolean enabled = properties.getSecurity().isEnabled();
        if (!enabled) {
            log.warn("[SECURITÉ] scheduler.security.enabled=false : API ouverte (mode homelab). Activation : propriétés scheduler.security.enabled=true + issuer-uri OIDC.");
            http
                    .csrf(csrf -> csrf.disable())
                    .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health/**", "/actuator/prometheus", "/actuator/info").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/error").permitAll()
                        // connexion des agents : authentifiée par le jeton de l'agent (AuthentificationAgent), pas OIDC
                        .requestMatchers(AgentWebSocketConfig.CHEMINS).permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth
                        .bearerTokenResolver(jetonOidcHorsConnexionAgent())
                        .jwt(jwt -> {}));
        return http.build();
    }

    /**
     * Le jeton {@code Authorization: Bearer} d'une connexion d'agent n'est pas un JWT : il n'est pas lu comme tel (sinon
     * Spring Security le refuserait en 401 avant la poignée de main). Partout ailleurs, lecture par défaut.
     */
    private static BearerTokenResolver jetonOidcHorsConnexionAgent() {
        DefaultBearerTokenResolver parDefaut = new DefaultBearerTokenResolver();
        Set<String> connexionsAgent = Set.of(AgentWebSocketConfig.CHEMINS);
        return request -> {
            String contexte = request.getContextPath() == null ? "" : request.getContextPath();
            String chemin = request.getRequestURI().substring(contexte.length());
            return connexionsAgent.contains(chemin) ? null : parDefaut.resolve(request);
        };
    }

    /**
     * Décodeur de jetons : issuer OIDC obligatoire quand la sécurité est activée.
     * Sans issuer, la signature ne serait pas vérifiée et n'importe qui pourrait forger un jeton
     * « admin » (donc lancer des scripts SHELL) : on refuse de démarrer plutôt que d'ouvrir l'API.
     */
    @Bean
    @ConditionalOnProperty(name = "scheduler.security.enabled", havingValue = "true")
    org.springframework.security.oauth2.jwt.JwtDecoder jwtDecoder(SchedulerProperties properties) {
        String issuer = properties.getSecurity().getIssuerUri();
        if (issuer == null || issuer.isBlank()) {
            throw new IllegalStateException(
                    "scheduler.security.enabled=true exige scheduler.security.issuer-uri (OIDC) : "
                            + "les jetons ne peuvent pas être acceptés sans vérification de signature");
        }
        return org.springframework.security.oauth2.jwt.JwtDecoders.fromIssuerLocation(issuer);
    }
}
