package com.homelab.app;

import org.junit.jupiter.api.Test;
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

/** OIDC activé : seule la route des webhooks est ouverte (401 par le jeton du déclencheur, pas par OIDC) ; le reste exige OIDC. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class WebhookSecuriteTest {

    @TestBean
    JwtDecoder jwtDecoder;

    static JwtDecoder jwtDecoder() {
        return token -> {
            throw new BadJwtException("aucun jeton OIDC valide dans ce test");
        };
    }

    @LocalServerPort int port;

    private RestClient rest() {
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory()).baseUrl("http://localhost:" + port).build();
    }

    @Test
    void laRouteDuWebhookEstOuverteMaisExigeLeJeton() {
            // déclencheur inconnu : 401 du service, pas du filtre OIDC
        assertThatThrownBy(() -> rest().post().uri("/api/v1/hooks/12345").header("X-Hook-Token", "x").retrieve().toBodilessEntity())
                .isInstanceOfSatisfying(HttpClientErrorException.class, e -> {
                    assertThat(e.getStatusCode().value()).isEqualTo(401);
                    // 401 de l'application (JSON) et non de l'entrée OIDC (qui répond avec WWW-Authenticate)
                    assertThat(e.getResponseHeaders().getContentType().toString()).contains("application/json");
                    assertThat(e.getResponseHeaders().containsHeader("WWW-Authenticate")).isFalse();
                });
        assertThatThrownBy(() -> rest().post().uri("/api/v1/hooks/12345").retrieve().toBodilessEntity())
                .isInstanceOfSatisfying(HttpClientErrorException.class, e -> {
                    assertThat(e.getStatusCode().value()).isEqualTo(401);
                    assertThat(e.getResponseHeaders().containsHeader("WWW-Authenticate")).isFalse();
                });
    }

    @Test
    void lesAutresRoutesDuDeclencheurExigentOidc() {
        assertThatThrownBy(() -> rest().post().uri("/api/v1/triggers/1/webhook/rotate").retrieve().toBodilessEntity())
                .isInstanceOfSatisfying(HttpClientErrorException.class, e -> {
                    assertThat(e.getStatusCode().value()).isEqualTo(401);
                    assertThat(e.getResponseHeaders().containsHeader("WWW-Authenticate")).isTrue(); // entrée OIDC
                });
    }
}
