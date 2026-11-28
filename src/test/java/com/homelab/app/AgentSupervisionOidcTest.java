package com.homelab.app;

import com.homelab.app.agent.AgentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Sécurité OIDC activée : le jeton de l'agent n'est pas lu comme un JWT sur les routes du superviseur. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class AgentSupervisionOidcTest {

    @TestBean
    JwtDecoder jwtDecoder;

    static JwtDecoder jwtDecoder() {
        return token -> {
            throw new BadJwtException("aucun jeton OIDC valide dans ce test");
        };
    }

    @LocalServerPort int port;
    @Autowired AgentService service;

    @Test
    void leSuperviseurSAuthentifieAvecLeJetonDeLAgent() {
        String jeton = service.creer("sup-oidc-" + System.nanoTime(), null, null, "test").jeton();
        RestClient rest = RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port).build();
        String corps = rest.get().uri("/api/v1/agents/supervision/ordre").header("Authorization", "Bearer " + jeton)
                .retrieve().body(String.class);
        assertThat(corps).contains("\"ordreId\":0");
        assertThatThrownBy(() -> rest.get().uri("/api/v1/agents/supervision/ordre")
                .header("Authorization", "Bearer inconnu").retrieve().toBodilessEntity())
                .isInstanceOfSatisfying(HttpClientErrorException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(401));
    }
}
