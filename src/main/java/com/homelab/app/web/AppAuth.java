package com.homelab.app.web;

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
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Autorisation par droits : un droit est un triplet (portée, type d'objet, action), porté par les profils de
 * l'utilisateur (clé : claim {@code sub} du jeton). Voir {@link DroitsEffectifs} pour les implications.
 *
 * <p>Accès à une application (chaîne) pour (type, action) : accordé si le profil a le droit sur (a) l'environnement de la
 * chaîne ({@code ENV:<code>}), OU (b) la chaîne elle-même ({@code APP:<id>}). Un objet d'environnement (connexion,
 * calendrier, ressource) se juge sur son seul environnement. Les droits s'additionnent (jamais de refus) ; voir
 * {@link #possede(Chain, TypeDroit, ActionDroit)}.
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

    /** Job : la chaîne qui le possède (règle a, b). Un job sans chaîne propriétaire n'a aucun droit. */
    public void assertDroit(Job job, TypeDroit type, ActionDroit action) {
        if (!possede(job, type, action)) {
            Long chainId = job == null ? null : job.getChainId();
            throw new AccessDeniedException("Droit manquant : "
                    + new CodeDroit(chainId == null ? null : CodeDroit.porteeApplication(chainId), type, action).code());
        }
    }

    public boolean possede(Job job, TypeDroit type, ActionDroit action) {
        return !isEnabled() || acces(type, action).permet(job);
    }

    public boolean isEnabled() {
        return properties.getSecurity().isEnabled();
    }

    /** Lève un 403 si ni l'environnement, ni la chaîne ne donne ce droit (règle a, b). */
    public void assertDroit(Chain chain, TypeDroit type, ActionDroit action) {
        if (!possede(chain, type, action)) {
            throw new AccessDeniedException("Droit manquant : "
                    + new CodeDroit(chain == null || chain.getId() == null ? null : CodeDroit.porteeApplication(chain.getId()),
                    type, action).code());
        }
    }

    /** Objet rattaché à un environnement (connexion, calendrier, ressource) ou création d'une application dans un environnement. */
    public void assertDroit(Environment environnement, TypeDroit type, ActionDroit action) {
        if (!possede(environnement, type, action)) {
            throw new AccessDeniedException("Droit manquant : "
                    + new CodeDroit(environnement == null || environnement.getCode() == null ? null
                    : CodeDroit.porteeEnvironnement(environnement.getCode()), type, action).code());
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

    public boolean possede(Environment environnement, TypeDroit type, ActionDroit action) {
        return !isEnabled() || acces(type, action).permet(environnement);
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

        /** Job : règle (a, b) de la chaîne propriétaire ; sans chaîne propriétaire, refusé. */
        public boolean permet(Job job) {
            if (tout) {
                return true;
            }
            if (job == null) {
                return false;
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

        /** Application (chaîne) : son environnement, ou elle-même. */
        public boolean permet(Chain chain) {
            if (tout) {
                return true;
            }
            if (chain == null) {
                return false;
            }
            return (chain.getId() != null && portees.contains(CodeDroit.porteeApplication(chain.getId())))
                    || permet(chain.getEnvironment());
        }

        /** Objet d'environnement (connexion, calendrier, ressource) : l'environnement. */
        public boolean permet(Environment environnement) {
            return tout || (environnement != null && permetEnvironnement(environnement.getCode()));
        }

        /** Chaîne décrite par ses seules clés (planning, historique) : identifiant et code d'environnement. */
        public boolean permet(Long chainId, String codeEnvironnement) {
            return tout || (chainId != null && portees.contains(CodeDroit.porteeApplication(chainId)))
                    || permetEnvironnement(codeEnvironnement);
        }

        /** Une portée d'environnement (code) : sans application ni chaîne sous la main. */
        public boolean permetEnvironnement(String codeEnvironnement) {
            return tout || (codeEnvironnement != null && portees.contains(CodeDroit.porteeEnvironnement(codeEnvironnement)));
        }
    }

    /**
     * Écriture d'une connexion, d'un calendrier ou d'une ressource (#281) : le droit d'environnement du propriétaire
     * ({@code ENV:<code>}) ou le droit global ; un objet sans propriétaire (global ou partagé) n'exige que le droit global.
     */
    public void assertEcritureObjet(TypeDroit type, Environment proprietaire) {
        if (!isEnabled() || possedeGlobal(type, ActionDroit.WRITE)
                || (proprietaire != null && possede(proprietaire, type, ActionDroit.WRITE))) {
            return;
        }
        throw new AccessDeniedException("Droit manquant : " + new CodeDroit(proprietaire == null || proprietaire.getCode() == null
                ? null : CodeDroit.porteeEnvironnement(proprietaire.getCode()), type, ActionDroit.WRITE).code());
    }

    /** Lecture, un seul calcul de droits pour toute une liste : voir {@link LectureObjets#permet}. */
    public LectureObjets lectureObjets(TypeDroit type) {
        if (!isEnabled() || possedeGlobal(type, ActionDroit.READ)) {
            return new LectureObjets(true, Acces.TOUT, Acces.TOUT, true);
        }
        Acces chaines = acces(TypeDroit.CHAINE, ActionDroit.READ);
        boolean voitUnEnvironnement = possedeGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ) || !chaines.portees().isEmpty();
        return new LectureObjets(false, acces(type, ActionDroit.READ), chaines, voitUnEnvironnement);
    }

    /**
     * Lecture d'une connexion, d'un calendrier ou d'une ressource (#281). Lisible : avec le droit global de ce type ; par le
     * droit de ce type sur l'environnement propriétaire ou sur un environnement de partage ; par quiconque voit l'environnement
     * propriétaire ou un environnement de partage (une application lisible, c'est-à-dire un droit {@code CHAINE:READ}) ;
     * un objet global (ni propriétaire ni partage) l'est de tout utilisateur qui voit au moins un environnement.
     */
    public static final class LectureObjets {
        private final boolean tout;
        private final Acces dutype;
        private final Acces chaines;
        private final boolean voitUnEnvironnement;

        LectureObjets(boolean tout, Acces dutype, Acces chaines, boolean voitUnEnvironnement) {
            this.tout = tout;
            this.dutype = dutype;
            this.chaines = chaines;
            this.voitUnEnvironnement = voitUnEnvironnement;
        }

        public boolean permet(Environment proprietaire, java.util.Collection<Environment> partages) {
            if (tout) {
                return true;
            }
            if (proprietaire == null && partages.isEmpty()) {
                return voitUnEnvironnement;
            }
            return (proprietaire != null && voit(proprietaire)) || partages.stream().anyMatch(this::voit);
        }

        private boolean voit(Environment e) {
            return dutype.permet(e) || chaines.permetEnvironnement(e.getCode());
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

    public boolean possedeGlobal(TypeDroit type, ActionDroit action) {
        return !isEnabled() || droits.possede(sujet(current()), new CodeDroit(null, type, action));
    }

    /** Droit global pour une authentification fournie (canal temps réel, hors du thread de la requête). */
    public boolean possedeGlobal(Authentication auth, TypeDroit type, ActionDroit action) {
        return !isEnabled() || droits.possede(sujet(auth), new CodeDroit(null, type, action));
    }

    /**
     * Portées ({@code ENV:<code>}, {@code APP:<id>}) dont l'utilisateur peut lire ce type d'objet ;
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

    /** Vrai si {@code code} figure dans l'ensemble de codes d'applications ({@code "*"} = toutes). */
    public static boolean dans(Set<String> codes, String code) {
        return codes.contains("*") || codes.contains(code);
    }

    /**
     * Identifiant de la personne qui agit : {@code preferred_username} du jeton quand la sécurité est activée (l'en-tête
     * {@code X-Operator} n'est alors pas cru), sinon l'en-tête (« console » sans en-tête).
     */
    public String identite(String enTeteOperateur) {
        return isEnabled() ? operatorName() : OperatorIdentity.resolve(enTeteOperateur);
    }

    /** Nom affiché (claim {@code name} du jeton), {@code null} sans jeton ou sans ce claim. */
    public String nomAffiche() {
        Authentication auth = current();
        if (auth instanceof JwtAuthenticationToken jwt) {
            Object nom = jwt.getToken().getClaims().get("name");
            return nom == null ? null : String.valueOf(nom);
        }
        return null;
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
