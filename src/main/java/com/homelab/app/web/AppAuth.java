package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.repository.ChainRepository;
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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Autorisation par droits : un droit est un triplet (portée, type d'objet, action), porté par les profils de
 * l'utilisateur (clé : claim {@code sub} du jeton). Voir {@link DroitsEffectifs} pour les implications.
 *
 * <p>Accès à une application (chaîne) pour (type, action) : accordé si le profil a le droit sur (a) l'environnement de la
 * chaîne ({@code ENV:<code>}), OU (b) la chaîne elle-même ({@code APP:<id>}), OU (c) l'ancien regroupement de la chaîne
 * (code de l'application héritée, inchangé). Les droits s'additionnent (jamais de refus) ; voir
 * {@link #possede(Chain, TypeDroit, ActionDroit)}. Les méthodes restées sur {@link Application} ne connaissent que (c).
 *
 * Sécurité désactivée : tout est permis. Sécurité activée : pas d'authentification, ou une authentification qui
 * n'est pas un jeton JWT, vaut « aucun droit » (jamais le mode ouvert).
 */
@Component
public class AppAuth {

    private static final Set<String> TOUT = Set.of("*");

    private final SchedulerProperties properties;
    private final DroitsEffectifs droits;
    private final ChainRepository chainRepository;

    public AppAuth(SchedulerProperties properties, DroitsEffectifs droits, ChainRepository chainRepository) {
        this.properties = properties;
        this.droits = droits;
        this.chainRepository = chainRepository;
    }

    private Optional<Chain> chaine(Long id) {
        return id == null ? Optional.empty() : chainRepository.findById(id);
    }

    /** Job : son ancien regroupement, ou (job propre d'une chaîne) la chaîne qui le possède (règle a, b, c). */
    public void assertDroit(Job job, TypeDroit type, ActionDroit action) {
        if (!possede(job, type, action)) {
            throw new AccessDeniedException("Droit manquant : "
                    + new CodeDroit(job == null || job.getApplication() == null ? null : job.getApplication().getCode(),
                    type, action).code());
        }
    }

    public boolean possede(Job job, TypeDroit type, ActionDroit action) {
        return !isEnabled() || acces(type, action).permet(job);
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

    /** Lève un 403 si ni l'environnement, ni la chaîne, ni son ancien regroupement ne donne ce droit (règle a, b, c). */
    public void assertDroit(Chain chain, TypeDroit type, ActionDroit action) {
        if (!possede(chain, type, action)) {
            throw new AccessDeniedException("Droit manquant : "
                    + new CodeDroit(chain == null || chain.getApplication() == null ? null : chain.getApplication().getCode(),
                    type, action).code());
        }
    }

    /**
     * Objet rattaché à un environnement (connexion, calendrier) ou création d'une application dans un environnement :
     * droit d'environnement, ou droit sur l'ancien regroupement {@code legacy} (nul toléré).
     */
    public void assertDroit(Environment environnement, Application legacy, TypeDroit type, ActionDroit action) {
        if (!possede(environnement, legacy, type, action)) {
            throw new AccessDeniedException("Droit manquant : "
                    + new CodeDroit(legacy == null ? null : legacy.getCode(), type, action).code());
        }
    }

    public boolean possede(Chain chain, TypeDroit type, ActionDroit action) {
        if (!isEnabled()) {
            return true;
        }
        if (chain == null) {
            return false;
        }
        return acces(type, action).permet(chain);
    }

    public boolean possede(Environment environnement, Application legacy, TypeDroit type, ActionDroit action) {
        return !isEnabled() || acces(type, action).permet(environnement, legacy);
    }

    /**
     * Portées sur lesquelles l'utilisateur a (type, action), pour filtrer des listes : un seul calcul, puis un test par
     * objet. Sécurité désactivée : tout passe.
     */
    public Acces acces(TypeDroit type, ActionDroit action) {
        return isEnabled() ? new Acces(false, droits.applicationsAvec(sujet(current()), type, action), this::chaine) : Acces.TOUT;
    }

    /** Même chose pour une authentification fournie (canal temps réel, hors du thread de la requête). */
    public Acces acces(Authentication auth, TypeDroit type, ActionDroit action) {
        return isEnabled() ? new Acces(false, droits.applicationsAvec(sujet(auth), type, action), this::chaine) : Acces.TOUT;
    }

    /** Ensemble de portées lisibles : voir {@link AppAuth#acces(TypeDroit, ActionDroit)}. */
    public static final class Acces {
        static final Acces TOUT = new Acces(true, Set.of(), id -> Optional.empty());

        private final boolean tout;
        private final Set<String> portees;
        private final Function<Long, Optional<Chain>> chaines;
        /** Chaînes déjà résolues pour les jobs (une liste de jobs d'une même chaîne ne lit la chaîne qu'une fois). */
        private final Map<Long, Optional<Chain>> memo = new HashMap<>();

        Acces(boolean tout, Set<String> portees, Function<Long, Optional<Chain>> chaines) {
            this.tout = tout;
            this.portees = portees;
            this.chaines = chaines;
        }

        /** Job : ancien regroupement du job, ou règle (a, b, c) de la chaîne propriétaire quand il en a une. */
        public boolean permet(Job job) {
            if (tout) {
                return true;
            }
            if (job == null) {
                return false;
            }
            if (job.getApplication() != null && job.getApplication().getCode() != null
                    && portees.contains(job.getApplication().getCode())) {
                return true;
            }
            Long chainId = job.getChainId();
            if (chainId == null || portees.isEmpty()) {
                return false;
            }
            if (portees.contains(CodeDroit.porteeApplication(chainId))) {
                return true;
            }
            return memo.computeIfAbsent(chainId, chaines).map(this::permet).orElse(false);
        }

        public boolean tout() {
            return tout;
        }

        public Set<String> portees() {
            return portees;
        }

        /** Application (chaîne) : son environnement, elle-même, ou son ancien regroupement. */
        public boolean permet(Chain chain) {
            if (tout) {
                return true;
            }
            if (chain == null) {
                return false;
            }
            return (chain.getId() != null && portees.contains(CodeDroit.porteeApplication(chain.getId())))
                    || permet(chain.getEnvironment(), chain.getApplication());
        }

        /** Objet d'environnement (connexion, calendrier) : l'environnement, ou l'ancien regroupement. */
        public boolean permet(Environment environnement, Application legacy) {
            if (tout) {
                return true;
            }
            return (environnement != null && environnement.getCode() != null
                    && portees.contains(CodeDroit.porteeEnvironnement(environnement.getCode())))
                    || (legacy != null && legacy.getCode() != null && portees.contains(legacy.getCode()));
        }

        /** Chaîne décrite par ses seules clés (planning, historique) : identifiant, code d'environnement, ancien code. */
        public boolean permet(Long chainId, String codeEnvironnement, String codeAncien) {
            return tout || (chainId != null && portees.contains(CodeDroit.porteeApplication(chainId)))
                    || permetEnvironnement(codeEnvironnement) || permetAncien(codeAncien);
        }

        /** Une portée d'environnement (code) ou l'ancien regroupement (code) : sans application ni chaîne sous la main. */
        public boolean permetEnvironnement(String codeEnvironnement) {
            return tout || (codeEnvironnement != null && portees.contains(CodeDroit.porteeEnvironnement(codeEnvironnement)));
        }

        public boolean permetAncien(String codeApplication) {
            return tout || (codeApplication != null && portees.contains(codeApplication));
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

    public boolean possedeGlobal(TypeDroit type, ActionDroit action) {
        return !isEnabled() || droits.possede(sujet(current()), new CodeDroit(null, type, action));
    }

    /** Droit global pour une authentification fournie (canal temps réel, hors du thread de la requête). */
    public boolean possedeGlobal(Authentication auth, TypeDroit type, ActionDroit action) {
        return !isEnabled() || droits.possede(sujet(auth), new CodeDroit(null, type, action));
    }

    /**
     * Portées (ancien regroupement, {@code ENV:<code>}, {@code APP:<id>}) dont l'utilisateur peut lire ce type d'objet ;
     * {@code {"*"}} sécurité désactivée. Préférer {@link #acces(TypeDroit, ActionDroit)} pour filtrer des chaînes.
     */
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
            if (c.ancienne() && c.action() == ActionDroit.READ) {
                codes.add(c.portee());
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
