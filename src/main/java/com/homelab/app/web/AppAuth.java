package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Jalon 1 — autorisation par application (claims uniquement).
 *
 *   - scheduler.security.roles-claim (défaut "roles")   : admin / operator / reader
 *   - scheduler.security.apps-claim   (défaut "apps")   : codes d'applications autorisés, "*" = toutes
 *
 * La table application_acl existe pour une évolution (mapping IdP à venir) ;
 * elle n'entre pas dans l'application de la règle en jalon 1.
 */
@Component
public class AppAuth {

    private final SchedulerProperties properties;

    public AppAuth(SchedulerProperties properties) {
        this.properties = properties;
    }

    public boolean isEnabled() {
        return properties.getSecurity().isEnabled();
    }

    public boolean isAdmin() {
        Authentication auth = current();
        if (auth == null) {
            return true; // homelab : mode ouvert
        }
        return roles(auth).contains(properties.getSecurity().getAdminRole());
    }

    /** Codes d'applications accessibles en lecture (ou "*" si admin / mode ouvert). */
    public Set<String> allowedAppsCodes() {
        if (!properties.getSecurity().isEnabled()) {
            return Set.of("*");
        }
        if (isAdmin()) {
            return Set.of("*");
        }
        return appsDuJeton(current());
    }

    /**
     * Même règle que {@link #allowedAppsCodes()} pour une authentification fournie : le canal temps réel la
     * calcule une fois à la connexion, hors du thread de la requête (le contexte de sécurité n'y est plus lié).
     * Sécurité activée et aucune authentification : aucun accès (jamais le mode ouvert).
     */
    public Set<String> allowedAppsCodes(Authentication auth) {
        if (!properties.getSecurity().isEnabled()) {
            return Set.of("*");
        }
        if (auth == null) {
            return Set.of();
        }
        if (roles(auth).contains(properties.getSecurity().getAdminRole())) {
            return Set.of("*");
        }
        return appsDuJeton(auth);
    }

    private Set<String> appsDuJeton(Authentication auth) {
        if (auth instanceof JwtAuthenticationToken jwt) {
            Object claim = jwt.getToken().getClaims().get(properties.getSecurity().getAppsClaim());
            if (claim instanceof List<?> list) {
                return list.stream().map(String::valueOf).collect(Collectors.toSet());
            }
            if (claim instanceof String s && !s.isBlank()) {
                return java.util.Arrays.stream(s.split(",")).map(String::trim)
                        .collect(Collectors.toSet());
            }
        }
        return Set.of();
    }

    public boolean canAccessApplication(String applicationCode) {
        if (applicationCode == null) return false;
        Set<String> allowed = allowedAppsCodes();
        return allowed.contains("*") || allowed.contains(applicationCode);
    }

    /** Mentions d'effet : peut lire/l'afficher. */
    public void assertRead(Application app) {
        if (!canAccessApplication(app.getCode())) {
            throw new AccessDeniedException("Application non autorisée : " + app.getCode());
        }
    }

    /** Mentions d'effet : peut créer/modifier/relancer. */
    public void assertOperate(Application app) {
        Authentication auth = current();
        boolean roleOk;
        if (auth == null) {
            roleOk = true; // homelab
        } else {
            Set<String> roles = roles(auth);
            roleOk = roles.contains(properties.getSecurity().getAdminRole())
                    || roles.contains(properties.getSecurity().getOperatorRole());
        }
        if (!roleOk || !canAccessApplication(app.getCode())) {
            throw new AccessDeniedException("Application non autorisée en écriture : " + app.getCode());
        }
    }

    public void assertAdmin() {
        if (!isAdmin()) {
            throw new AccessDeniedException("Rôle admin requis");
        }
    }

    public void assertOperator() {
        Authentication auth = current();
        if (auth == null) return;
        Set<String> roles = roles(auth);
        if (!roles.contains(properties.getSecurity().getAdminRole())
                && !roles.contains(properties.getSecurity().getOperatorRole())) {
            throw new AccessDeniedException("Rôle operator requis");
        }
    }

    public String operatorName() {
        Authentication auth = current();
        if (auth == null) return "homelab";
        if (auth instanceof JwtAuthenticationToken jwt) {
            Object preferred = jwt.getToken().getClaims().get("preferred_username");
            return preferred != null ? String.valueOf(preferred) : jwt.getName();
        }
        return auth.getName();
    }

    public Set<String> roles(Authentication auth) {
        if (auth instanceof JwtAuthenticationToken jwt) {
            Object claim = jwt.getToken().getClaims().get(properties.getSecurity().getRolesClaim());
            if (claim instanceof List<?> list) {
                return list.stream().map(String::valueOf).collect(Collectors.toSet());
            }
        }
        return auth == null ? Set.of()
                : auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    protected Authentication current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken) {
            return null; // pas d'utilisateur réel
        }
        return auth;
    }
}
