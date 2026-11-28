package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.DroitsEffectifs;
import com.homelab.app.securite.Droit;
import com.homelab.app.securite.UtilisateurRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Comparator;
import java.util.List;

/** Configuration publique de la sécurité (pour l'interface) et identité de l'utilisateur courant. */
@Tag(name = "Sécurité", description = "Configuration de sécurité publique et identité courante")
@RestController
@RequestMapping("/api/v1")
public class SecuriteController {

    public record ConfigPublique(boolean enabled, String issuer, String clientId) {
    }

    public record Moi(String identifiant, String nom, List<String> profils, List<String> droits,
                      String consoleUtilisateursUrl, boolean propositionObligatoire) {
    }

    private final SchedulerProperties properties;
    private final DroitsEffectifs droits;
    private final UtilisateurRepository utilisateurs;
    private final CatalogueDroits catalogue;

    public SecuriteController(SchedulerProperties properties, DroitsEffectifs droits,
                              UtilisateurRepository utilisateurs, CatalogueDroits catalogue) {
        this.properties = properties;
        this.droits = droits;
        this.utilisateurs = utilisateurs;
        this.catalogue = catalogue;
    }

    @GetMapping("/config/securite")
    public ConfigPublique config() {
        SchedulerProperties.Security s = properties.getSecurity();
        return new ConfigPublique(s.isEnabled(), s.getIssuerUri(), s.getClientId());
    }

    @GetMapping("/me")
    @Transactional(readOnly = true)
    public Moi moi() {
        SchedulerProperties.Security s = properties.getSecurity();
        String console = s.getConsoleUtilisateursUrl() == null || s.getConsoleUtilisateursUrl().isBlank()
                ? null : s.getConsoleUtilisateursUrl();
        if (!s.isEnabled()) {
            List<String> tous = catalogue.catalogue().stream().map(Droit::codeDroit).map(CodeDroit::code).sorted().toList();
            return new Moi("homelab", "homelab", List.of("ADMIN"), tous, console, properties.getPublication().isPropositionObligatoire());
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwt)) {
            throw new AccessDeniedException("Authentification requise");
        }
        String sujet = jwt.getToken().getSubject();
        String identifiant = jwt.getToken().getClaimAsString("preferred_username");
        String nom = jwt.getToken().getClaimAsString("name");
        List<String> profils = utilisateurs.findBySujet(sujet)
                .map(u -> u.getProfils().stream().map(p -> p.getCode()).sorted().toList()).orElse(List.of());
        List<String> codes = droits.de(sujet).stream().map(CodeDroit::code).sorted(Comparator.naturalOrder()).toList();
        return new Moi(identifiant != null ? identifiant : sujet, nom, profils, codes, console,
                properties.getPublication().isPropositionObligatoire());
    }
}
