package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Job;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.DroitsEffectifs;
import com.homelab.app.securite.TypeDroit;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

/**
 * Autorisation par droits : un droit est un triplet (application ou GLOBAL, type d'objet, action), porté par les
 * profils de l'utilisateur (clé : claim {@code sub} du jeton). Voir {@link DroitsEffectifs} pour les implications.
 *
 * Sécurité désactivée : tout est permis. Sécurité activée : pas d'authentification, ou une authentification qui
 * n'est pas un jeton JWT, vaut « aucun droit » (jamais le mode ouvert).
 */
@Component
public class AppAuth {

    private static final Set<String> TOUT = Set.of("*");

    private final SchedulerProperties properties;
    private final DroitsEffectifs droits;

    public AppAuth(SchedulerProperties properties, DroitsEffectifs droits) {
        this.properties = properties;
        this.droits = droits;
    }

    public boolean isEnabled() {
        return properties.getSecurity().isEnabled();
    }

    /** Lève un 403 « Droit manquant : <code> » si l'utilisateur n'a pas ce droit sur cette application. */
    public void assertDroit(Application app, TypeDroit type, ActionDroit action) {
        if (!possede(app, type, action)) {
            throw new AccessDeniedException("Droit manquant : " + new CodeDroit(app == null ? null : app.getCode(), type, action).code());
        }
    }

    public void assertDroitGlobal(TypeDroit type, ActionDroit action) {
        if (!isEnabled()) {
            return;
        }
        if (!droits.possede(sujet(current()), new CodeDroit(null, type, action))) {
            throw new AccessDeniedException("Droit manquant : " + new CodeDroit(null, type, action).code());
        }
    }

    public boolean possede(Application app, TypeDroit type, ActionDroit action) {
        if (!isEnabled()) {
            return true;
        }
        if (app == null || app.getCode() == null) {
            return false;
        }
        return droits.possede(sujet(current()), new CodeDroit(app.getCode(), type, action));
    }

    /**
     * Sans {@code JOB:READ} sur l'application du job, le payload est renvoyé nul (il peut contenir des jetons).
     * À n'appeler que sur des entités détachées (lecture hors transaction) : jamais sur un job géré.
     */
    public Job sansPayloadSiIllisible(Job job) {
        if (job != null && !possede(job.getApplication(), TypeDroit.JOB, ActionDroit.READ)) {
            job.setTaskPayload(null);
        }
        return job;
    }

    public boolean possedeGlobal(TypeDroit type, ActionDroit action) {
        return !isEnabled() || droits.possede(sujet(current()), new CodeDroit(null, type, action));
    }

    /** Codes des applications dont l'utilisateur peut lire ce type d'objet ; {@code {"*"}} sécurité désactivée. */
    public Set<String> applicationsLisibles(TypeDroit type) {
        return applicationsAvec(type, ActionDroit.READ);
    }

    /** Codes des applications sur lesquelles l'utilisateur a ce droit ; {@code {"*"}} sécurité désactivée. */
    public Set<String> applicationsAvec(TypeDroit type, ActionDroit action) {
        return isEnabled() ? droits.applicationsAvec(sujet(current()), type, action) : TOUT;
    }

    /** Même chose pour une authentification fournie (canal temps réel, hors du thread de la requête). */
    public Set<String> applicationsLisibles(Authentication auth, TypeDroit type) {
        return isEnabled() ? droits.applicationsAvec(sujet(auth), type, ActionDroit.READ) : TOUT;
    }

    /**
     * Applications visibles dans la liste : au moins un droit READ sur l'application, toutes avec
     * {@code GLOBAL:APPLICATION:READ} ({@code {"*"}}).
     */
    public Set<String> applicationsVisibles() {
        if (!isEnabled()) {
            return TOUT;
        }
        String sujet = sujet(current());
        Set<CodeDroit> effectifs = droits.de(sujet);
        if (effectifs.contains(new CodeDroit(null, TypeDroit.APPLICATION, ActionDroit.READ))) {
            return TOUT;
        }
        Set<String> codes = new HashSet<>();
        for (CodeDroit c : effectifs) {
            if (c.application() != null && c.action() == ActionDroit.READ) {
                codes.add(c.application());
            }
        }
        return codes;
    }

    /** Vrai si {@code code} figure dans l'ensemble de codes d'applications ({@code "*"} = toutes). */
    public static boolean dans(Set<String> codes, String code) {
        return codes.contains("*") || codes.contains(code);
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

    /** Sujet du jeton ; null (donc aucun droit) pour toute authentification qui n'est pas un JWT. */
    private static String sujet(Authentication auth) {
        return auth instanceof JwtAuthenticationToken jwt ? jwt.getToken().getSubject() : null;
    }

    protected Authentication current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof AnonymousAuthenticationToken) {
            return null; // pas d'utilisateur réel
        }
        return auth;
    }
}
