package com.homelab.app.config;

import com.homelab.app.agent.AgentWebSocketConfig;
import com.homelab.app.agent.AuthentificationSupervision;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.web.WebhookController;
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
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.homelab.app.securite.ProfilRepository;
import com.homelab.app.securite.SynchroUtilisateurFiltre;
import com.homelab.app.securite.UtilisateurRepository;
import com.homelab.app.securite.ValidateurAzp;
import com.homelab.app.securite.VersionSecuriteRepository;

import java.util.List;
import java.util.Set;

@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, SchedulerProperties properties,
                                    UtilisateurRepository utilisateurs, ProfilRepository profils,
                                    VersionSecuriteRepository versions,
                                    PlatformTransactionManager transactions) throws Exception {
        boolean enabled = properties.getSecurity().isEnabled();
        if (!enabled) {
            log.warn("[SECURITÉ] scheduler.security.enabled=false : API ouverte (mode homelab). Activation : propriétés scheduler.security.enabled=true + issuer-uri OIDC.");
            http
                    .csrf(csrf -> csrf.disable())
                    .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
            return http.build();
        }
        verifierAdminsInitiaux(properties);
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterAfter(new SynchroUtilisateurFiltre(properties.getSecurity(), utilisateurs, profils, versions,
                        new TransactionTemplate(transactions)), BearerTokenAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health/**", "/actuator/prometheus", "/actuator/info").permitAll()
                        .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .requestMatchers("/error").permitAll()
                        // l'interface se configure seule avant toute connexion
                        .requestMatchers("/api/config/securite", "/api/v1/config/securite").permitAll()
                        // connexion des agents : authentifiée par le jeton de l'agent (AuthentificationAgent), pas OIDC
                        .requestMatchers(AgentWebSocketConfig.CHEMINS).permitAll()
                        // superviseur des agents : authentifié par le jeton de l'agent (AuthentificationSupervision)
                        .requestMatchers(AuthentificationSupervision.CHEMINS).permitAll()
                        // webhook : authentifié par le jeton du déclencheur (X-Hook-Token), seule route d'écriture ouverte
                        .requestMatchers(org.springframework.http.HttpMethod.POST, WebhookController.CHEMINS).permitAll()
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
            return connexionsAgent.contains(chemin) || AuthentificationSupervision.ROUTES.matches(request) ? null
                    : parDefaut.resolve(request);
        };
    }

    /** Sécurité activée sans administrateur initial : personne ne pourrait jamais administrer les droits. */
    public static void verifierAdminsInitiaux(SchedulerProperties properties) {
        List<String> admins = properties.getSecurity().getAdminsInitiaux();
        if (admins == null || admins.stream().noneMatch(a -> a != null && !a.isBlank())) {
            throw new IllegalStateException(
                    "scheduler.security.enabled=true exige scheduler.security.admins-initiaux (au moins un identifiant) : "
                            + "sans administrateur, personne ne pourrait attribuer de droits");
        }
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
        verifierAdminsInitiaux(properties);
        NimbusJwtDecoder decodeur = (NimbusJwtDecoder) JwtDecoders.fromIssuerLocation(issuer);
        decodeur.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new ValidateurAzp(properties.getSecurity().getClientId())));
        return decodeur;
    }
}
