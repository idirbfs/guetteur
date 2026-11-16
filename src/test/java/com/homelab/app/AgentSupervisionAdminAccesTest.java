package com.homelab.app;

import com.homelab.app.web.SupervisionAdminController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** La désinstallation exige GLOBAL:ADMINISTRATION:WRITE ; GLOBAL:AGENT:WRITE suffit pour le reste. */
@SpringBootTest
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class AgentSupervisionAdminAccesTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired SupervisionAdminController controleur;
    @Autowired ApplicationContext contexte;

    @AfterEach
    void nettoyer() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void desinstallerExigeAdministration403() {
        new DroitsDeTest(contexte).utilisateur("sup-agent-writer", "GLOBAL:AGENT:WRITE");
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("sup-agent-writer")
                .claim("preferred_username", "sup-agent-writer").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        assertThatThrownBy(() -> controleur.desinstaller(1L, null, null)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void abandonnerExigeAgentWrite403() {
        new DroitsDeTest(contexte).utilisateur("sup-agent-reader", "GLOBAL:AGENT:READ");
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("sup-agent-reader")
                .claim("preferred_username", "sup-agent-reader").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        assertThatThrownBy(() -> controleur.abandonner(1L, null)).isInstanceOf(AccessDeniedException.class);
    }
}
