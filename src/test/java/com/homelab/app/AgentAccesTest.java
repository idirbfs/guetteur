package com.homelab.app;

import com.homelab.app.web.AgentController;
import com.homelab.app.web.AgentController.AgentRequest;
import com.homelab.app.web.AgentController.ModificationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Droits sur l'API des agents : tout (écritures, suspension, reprise, jeton) exige {@code GLOBAL:AGENT:WRITE}, la
 * lecture {@code GLOBAL:AGENT:READ}. Le contrôleur est appelé directement avec une authentification posée
 * ({@code AppAuth} lit le sujet du jeton de l'authentification courante, les droits viennent de la base).
 */
@SpringBootTest
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class AgentAccesTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired AgentController controller;
    @Autowired ApplicationContext contexte;

    @AfterEach
    void nettoyer() {
        SecurityContextHolder.clearContext();
    }

    private void connecte(String sujet, String... droits) {
        new DroitsDeTest(contexte).utilisateur(sujet, droits);
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(sujet)
                .claim("preferred_username", sujet).issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @Test
    void celuiQuiAEcritureSurLesAgentsPeutToutFaire() {
        connecte("agents-ecriture", "GLOBAL:AGENT:WRITE");
        long id = controller.creer(new AgentRequest("acces-admin-" + System.nanoTime(), "d", 3), null)
                .getBody().agent().id();
        controller.modifier(id, new ModificationRequest("d2", 4), null);
        controller.suspendre(id, null);
        controller.reprendre(id, null);
        controller.regenerer(id, null);
        assertThat(controller.detail(id).agent().id()).isEqualTo(id); // WRITE implique READ
        controller.supprimer(id, null);
    }

    @Test
    void unLecteurDAgentsLitMaisNeSuspendNiNeCreeNiNeModifieNiNeSupprimeNeRegenere() {
        connecte("agents-ecriture-2", "GLOBAL:AGENT:WRITE");
        long id = controller.creer(new AgentRequest("acces-lecteur-" + System.nanoTime(), null, null), null)
                .getBody().agent().id();

        connecte("agents-lecture", "GLOBAL:AGENT:READ");
        assertThat(controller.liste()).isNotEmpty();
        assertThat(controller.detail(id).agent().id()).isEqualTo(id);
        assertThatThrownBy(() -> controller.suspendre(id, null)).isInstanceOf(AccessDeniedException.class)
                .hasMessage("Droit manquant : GLOBAL:AGENT:WRITE");
        assertThatThrownBy(() -> controller.reprendre(id, null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.creer(new AgentRequest("intrus", null, null), null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.modifier(id, new ModificationRequest("x", 2), null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.regenerer(id, null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.supprimer(id, null)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void sansAucunDroitLaListeEtLeDetailSontRefuses() {
        connecte("agents-ecriture-3", "GLOBAL:AGENT:WRITE");
        long id = controller.creer(new AgentRequest("acces-nul-" + System.nanoTime(), null, null), null)
                .getBody().agent().id();

        connecte("agents-rien");
        assertThatThrownBy(() -> controller.liste()).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> controller.detail(id)).isInstanceOf(AccessDeniedException.class)
                .hasMessage("Droit manquant : GLOBAL:AGENT:READ");
    }
}
