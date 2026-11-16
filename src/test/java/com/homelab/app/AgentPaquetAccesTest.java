package com.homelab.app;

import com.homelab.app.web.PaquetAgentController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sans {@code GLOBAL:ADMINISTRATION:WRITE}, le dépôt d'un paquet est refusé (403). */
@SpringBootTest
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class AgentPaquetAccesTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired PaquetAgentController controller;
    @Autowired ApplicationContext contexte;

    @AfterEach
    void nettoyer() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void sansDroitAdministration403() throws Exception {
        new DroitsDeTest(contexte).utilisateur("paquet-lecteur", "GLOBAL:AGENT:WRITE");
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("paquet-lecteur")
                .claim("preferred_username", "paquet-lecteur").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        MockMultipartFile f = new MockMultipartFile("fichier", "a.jar", "application/java-archive", new byte[]{'P', 'K', 3, 4});
        assertThatThrownBy(() -> controller.deposer(f, null)).isInstanceOf(AccessDeniedException.class);
    }
}
