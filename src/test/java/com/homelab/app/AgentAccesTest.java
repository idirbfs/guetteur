package com.homelab.app;

import com.homelab.app.web.AgentController;
import com.homelab.app.web.AgentController.AgentRequest;
import com.homelab.app.web.AgentController.ModificationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Droits sur l'API des agents : écritures réservées à l'administrateur, suspension et reprise ouvertes aux
 * opérateurs, lecture ouverte. Le contrôleur est appelé directement avec une authentification posée (le décodeur OIDC
 * réel n'est pas nécessaire : {@code AppAuth} ne lit que les rôles de l'authentification courante).
 */
@SpringBootTest
class AgentAccesTest {

    @Autowired AgentController controller;

    @AfterEach
    void nettoyer() {
        SecurityContextHolder.clearContext();
    }

    private static void connecte(String role) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("roles", List.of(role))
                .claim("preferred_username", "u-" + role).issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @Test
    void lAdministrateurPeutToutFaire() {
        connecte("admin");
        long id = controller.creer(new AgentRequest("acces-admin-" + System.nanoTime(), "d", 3), null)
                .getBody().agent().id();
        controller.modifier(id, new ModificationRequest("d2", 4), null);
        controller.suspendre(id, null);
        controller.reprendre(id, null);
        controller.regenerer(id, null);
        controller.supprimer(id, null);
    }

    @Test
    void lOperateurSuspendEtReprendMaisNeCreeNiNeModifieNiNeSupprimeNeRegenere() {
        connecte("admin");
        long id = controller.creer(new AgentRequest("acces-operateur-" + System.nanoTime(), null, null), null)
                .getBody().agent().id();

        connecte("operator");
        controller.suspendre(id, null);
        controller.reprendre(id, null);
        assertThat(controller.liste()).isNotEmpty();
        assertThat(controller.detail(id).agent().id()).isEqualTo(id);

        assertThatThrownBy(() -> controller.creer(new AgentRequest("intrus", null, null), null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.modifier(id, new ModificationRequest("x", 2), null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.regenerer(id, null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.supprimer(id, null)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void unLecteurNePeutRienEcrireNiSuspendre() {
        connecte("admin");
        long id = controller.creer(new AgentRequest("acces-lecteur-" + System.nanoTime(), null, null), null)
                .getBody().agent().id();

        connecte("reader");
        assertThat(controller.detail(id).agent().id()).isEqualTo(id);
        assertThatThrownBy(() -> controller.suspendre(id, null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.reprendre(id, null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.creer(new AgentRequest("intrus", null, null), null))
                .isInstanceOf(AccessDeniedException.class);
    }
}
