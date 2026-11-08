package com.homelab.app.config;

import com.homelab.app.scheduler.SchedulerProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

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
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> {}));
        return http.build();
    }

    /** Décodeur de jetons : issuer OIDC si configuré, sinon décodage non vérifié (homelab/test forcé). */
    @Bean
    @ConditionalOnProperty(name = "scheduler.security.enabled", havingValue = "true")
    org.springframework.security.oauth2.jwt.JwtDecoder jwtDecoder(SchedulerProperties properties) {
        String issuer = properties.getSecurity().getIssuerUri();
        if (issuer != null && !issuer.isBlank()) {
            return org.springframework.security.oauth2.jwt.JwtDecoders.fromIssuerLocation(issuer);
        }
        log.warn("[SÉCURITÉ] enabled=true sans issuer-uri : jetons acceptés SANS vérification de signature (homelab/tests).");
        return token -> {
            try {
                com.nimbusds.jwt.JWT parsed = com.nimbusds.jwt.JWTParser.parse(token);
                java.util.Map<String, Object> claims = parsed.getJWTClaimsSet().getClaims();
                java.util.Map<String, Object> headers = parsed.getHeader().toJSONObject();
                return org.springframework.security.oauth2.jwt.Jwt.withTokenValue(token)
                        .headers(h -> h.putAll(headers))
                        .claims(c -> c.putAll(claims))
                        .build();
            } catch (java.text.ParseException e) {
                throw new org.springframework.security.oauth2.jwt.JwtException("jeton illisible", e);
            }
        };
    }
}
