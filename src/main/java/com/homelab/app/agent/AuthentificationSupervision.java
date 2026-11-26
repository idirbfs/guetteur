package com.homelab.app.agent;

import com.homelab.app.repository.AgentRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.io.IOException;
import java.util.Optional;

/**
 * Authentification du superviseur d'un agent : en-tête {@code Authorization: Bearer <jeton de l'agent>}, agent retrouvé
 * par l'empreinte SHA-256 du jeton ({@link Jetons#empreinte}), jamais par le jeton. Tout échec (en-tête absent, mal
 * formé ou répété, jeton inconnu, régénéré, agent supprimé) : 401 sans corps et {@code WWW-Authenticate: Bearer}.
 * L'identité de l'agent n'existe que dans l'attribut de requête {@link #ATTRIBUT_AGENT_ID} : aucune route ne prend
 * d'identifiant d'agent en paramètre. Ne s'applique qu'aux routes du superviseur ; le jeton n'est ni conservé ni
 * journalisé.
 */
@Component
public class AuthentificationSupervision extends OncePerRequestFilter {

    /** Attribut de requête : identifiant de l'agent authentifié ({@link Long}). */
    public static final String ATTRIBUT_AGENT_ID = "supervision.agent.id";

    /** Routes du superviseur, sous les deux préfixes du projet (ouvertes dans {@code SecurityConfig}). */
    public static final String[] CHEMINS = {"/api/v1/agents/supervision/**", "/api/agents/supervision/**"};

    /**
     * Même mécanisme de correspondance que le {@code permitAll} de {@code SecurityConfig} (chemin de servlet décodé et
     * normalisé, pas l'URI brute) : {@code /api/v1/agents/%73upervision/...} est bien filtré.
     */
    public static final RequestMatcher ROUTES = new OrRequestMatcher(
            java.util.Arrays.stream(CHEMINS).map(c -> PathPatternRequestMatcher.withDefaults().matcher(c)).toArray(RequestMatcher[]::new));
    private static final String PREFIXE_BEARER = "Bearer ";

    private final AgentRepository agents;

    public AuthentificationSupervision(AgentRepository agents) {
        this.agents = agents;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !ROUTES.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chaine)
            throws ServletException, IOException {
        Optional<Long> agent = jeton(request).map(Jetons::empreinte).flatMap(agents::findByJetonEmpreinte)
                .map(a -> a.getId());
        if (agent.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            return;
        }
        request.setAttribute(ATTRIBUT_AGENT_ID, agent.get());
        chaine.doFilter(request, response);
    }

    /** Le jeton d'un unique en-tête {@code Authorization: Bearer …} non vide ; vide sinon (en-tête répété compris). */
    private static Optional<String> jeton(HttpServletRequest request) {
        var entetes = java.util.Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
        if (entetes.size() != 1) {
            return Optional.empty();
        }
        String valeur = entetes.get(0);
        if (valeur == null || !valeur.regionMatches(true, 0, PREFIXE_BEARER, 0, PREFIXE_BEARER.length())) {
            return Optional.empty();
        }
        String jeton = valeur.substring(PREFIXE_BEARER.length()).strip();
        return jeton.isEmpty() ? Optional.empty() : Optional.of(jeton);
    }
}
