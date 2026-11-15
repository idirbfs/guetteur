package com.homelab.app.securite;

import com.homelab.app.scheduler.SchedulerProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Objects;

/**
 * Placé après l'authentification bearer : refuse (403) les jetons hors du groupe requis, puis crée ou met à jour
 * l'utilisateur en base et donne ADMIN aux administrateurs initiaux. N'est installé que sécurité activée.
 */
public class SynchroUtilisateurFiltre extends OncePerRequestFilter {

    static final Duration RAFRAICHISSEMENT = Duration.ofMinutes(5);
    static final String MESSAGE_REFUS = "Accès à l'ordonnanceur non accordé";

    private final SchedulerProperties.Security config;
    private final UtilisateurRepository utilisateurs;
    private final ProfilRepository profils;
    private final VersionSecuriteRepository versions;
    private final TransactionTemplate transaction;

    public SynchroUtilisateurFiltre(SchedulerProperties.Security config, UtilisateurRepository utilisateurs,
                                    ProfilRepository profils, VersionSecuriteRepository versions,
                                    TransactionTemplate transaction) {
        this.config = config;
        this.utilisateurs = utilisateurs;
        this.profils = profils;
        this.versions = versions;
        this.transaction = transaction;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jeton)) {
            chain.doFilter(request, response);
            return;
        }
        Jwt jwt = jeton.getToken();
        if (!dansLeGroupe(jwt)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"error\":\"" + MESSAGE_REFUS + "\"}");
            return;
        }
        synchroniser(jwt);
        chain.doFilter(request, response);
    }

    private boolean dansLeGroupe(Jwt jwt) {
        Object groupes = jwt.getClaim(config.getGroupsClaim());
        return groupes instanceof Collection<?> c && c.stream().anyMatch(g -> config.getGroupeRequis().equals(g));
    }

    private void synchroniser(Jwt jwt) {
        try {
            transaction.executeWithoutResult(s -> appliquer(jwt));
        } catch (DataIntegrityViolationException e) {
            // deux premières requêtes simultanées du même utilisateur : la seconde retrouve la ligne créée
            transaction.executeWithoutResult(s -> appliquer(jwt));
        }
    }

    private void appliquer(Jwt jwt) {
        String sujet = jwt.getSubject();
        if (sujet == null || sujet.isBlank()) {
            return;
        }
        String identifiant = jwt.getClaimAsString("preferred_username");
        if (identifiant == null || identifiant.isBlank()) {
            identifiant = sujet;
        }
        String nom = jwt.getClaimAsString("name");
        String email = jwt.getClaimAsString("email");
        Instant maintenant = Instant.now();

        Utilisateur u = utilisateurs.findBySujet(sujet).orElse(null);
        boolean modifie = false;
        if (u == null) {
            u = new Utilisateur();
            u.setSujet(sujet);
            u.setPremiereConnexion(maintenant);
            u.setDerniereConnexion(maintenant);
            modifie = true;
        } else if (u.getDerniereConnexion().plus(RAFRAICHISSEMENT).isBefore(maintenant)) {
            u.setDerniereConnexion(maintenant);
            modifie = true;
        }
        if (!Objects.equals(u.getIdentifiant(), identifiant)) {
            u.setIdentifiant(identifiant);
            modifie = true;
        }
        if (!Objects.equals(u.getNom(), nom)) {
            u.setNom(nom);
            modifie = true;
        }
        if (!Objects.equals(u.getEmail(), email)) {
            u.setEmail(email);
            modifie = true;
        }
        if (config.getAdminsInitiaux().contains(identifiant)
                && u.getProfils().stream().noneMatch(p -> "ADMIN".equals(p.getCode()))) {
            // même ordre de verrous que CatalogueDroits : verrou de version, écriture, incrément
            versions.verrouiller();
            Profil admin = profils.findByCode("ADMIN")
                    .orElseThrow(() -> new IllegalStateException("Profil système ADMIN introuvable"));
            u.getProfils().add(admin);
            utilisateurs.saveAndFlush(u);
            versions.incrementer();
            return;
        }
        if (modifie) {
            utilisateurs.saveAndFlush(u);
        }
    }
}
