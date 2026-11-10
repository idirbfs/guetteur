package com.homelab.app.tempsreel;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Un navigateur ne peut pas poser d'en-tête sur un WebSocket : le jeton OIDC arrive donc en paramètre
 * {@code ?access_token=}. Ce filtre, placé <b>avant</b> Spring Security, le recopie dans l'en-tête
 * {@code Authorization: Bearer} de la requête (un en-tête réel est prioritaire) pour que la validation soit
 * exactement celle du REST, et le <b>retire</b> de la requête vue ensuite : ni {@code getQueryString()}, ni les
 * paramètres, ni l'URI de la session WebSocket, ni les journaux de Spring ne contiennent plus le jeton.
 *
 * <p>Ne concerne que les requêtes GET d'ouverture WebSocket ({@code Upgrade: websocket}) vers les deux routes du
 * canal : aucune autre route n'accepte jamais de jeton en paramètre. Un paramètre répété est refusé (400).
 */
public class FiltreJetonWebSocket extends OncePerRequestFilter {

    static final String PARAMETRE = "access_token";

    private static final Set<String> CHEMINS = Set.of("/api/v1/ws/events", "/api/ws/events");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String contexte = request.getContextPath() == null ? "" : request.getContextPath();
        String chemin = request.getRequestURI().substring(contexte.length());
        String upgrade = request.getHeader("Upgrade");
        return !"GET".equals(request.getMethod()) || !CHEMINS.contains(chemin)
                || upgrade == null || !upgrade.equalsIgnoreCase("websocket");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requete = request.getQueryString();
        if (requete == null || requete.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        List<String> jetons = new ArrayList<>();
        List<String> autres = new ArrayList<>();
        for (String paire : requete.split("&")) {
            if (paire.isEmpty()) {
                continue;
            }
            int egal = paire.indexOf('=');
            String nom = decoder(egal < 0 ? paire : paire.substring(0, egal));
            if (PARAMETRE.equals(nom)) {
                jetons.add(egal < 0 ? "" : decoder(paire.substring(egal + 1)));
            } else {
                autres.add(paire);
            }
        }
        if (jetons.isEmpty()) {
            chain.doFilter(request, response);
            return;
        }
        if (jetons.size() > 1 || jetons.get(0).isBlank()) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        chain.doFilter(new RequeteSansJeton(request, jetons.get(0), String.join("&", autres)), response);
    }

    private static String decoder(String valeur) {
        try {
            return URLDecoder.decode(valeur, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return valeur;
        }
    }

    /** Requête dont le jeton est passé en en-tête {@code Authorization} et absent de l'URL et des paramètres. */
    private static final class RequeteSansJeton extends HttpServletRequestWrapper {

        private final String jeton;
        private final String requeteRestante;

        RequeteSansJeton(HttpServletRequest request, String jeton, String requeteRestante) {
            super(request);
            this.jeton = jeton;
            this.requeteRestante = requeteRestante;
        }

        private boolean enTeteReel() {
            return super.getHeader("Authorization") != null;
        }

        @Override
        public String getQueryString() {
            return requeteRestante.isEmpty() ? null : requeteRestante;
        }

        @Override
        public String getHeader(String nom) {
            if ("Authorization".equalsIgnoreCase(nom) && !enTeteReel()) {
                return "Bearer " + jeton;
            }
            return super.getHeader(nom);
        }

        @Override
        public Enumeration<String> getHeaders(String nom) {
            if ("Authorization".equalsIgnoreCase(nom) && !enTeteReel()) {
                return Collections.enumeration(List.of("Bearer " + jeton));
            }
            return super.getHeaders(nom);
        }

        @Override
        public Enumeration<String> getHeaderNames() {
            List<String> noms = new ArrayList<>(Collections.list(super.getHeaderNames()));
            if (!enTeteReel()) {
                noms.add("Authorization");
            }
            return Collections.enumeration(noms);
        }

        @Override
        public String getParameter(String nom) {
            return PARAMETRE.equals(nom) ? null : super.getParameter(nom);
        }

        @Override
        public String[] getParameterValues(String nom) {
            return PARAMETRE.equals(nom) ? null : super.getParameterValues(nom);
        }

        @Override
        public Map<String, String[]> getParameterMap() {
            Map<String, String[]> sans = new LinkedHashMap<>(super.getParameterMap());
            sans.remove(PARAMETRE);
            return Collections.unmodifiableMap(sans);
        }

        @Override
        public Enumeration<String> getParameterNames() {
            return Collections.enumeration(getParameterMap().keySet());
        }
    }
}
