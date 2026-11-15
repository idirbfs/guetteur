package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.protocole.MessageAgent;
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

/**
 * Sécurité OIDC activée : la connexion d'un agent n'est pas une authentification OIDC. Son jeton (en-tête
 * {@code Authorization: Bearer}) ne doit pas être pris pour un JWT par Spring Security (qui le refuserait en 401) :
 * seule la poignée de main de l'agent le vérifie. Le REST reste protégé. Le décodeur de jetons de test refuse tout.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class AgentConnexionSecuriteTest {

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
    void lAgentSeConnecteAvecSonJetonMalgreLaSecuriteOidc() throws Exception {
        String nom = "cnx-secu-" + System.nanoTime();
        AgentService.AgentCree cree = service.creer(nom, null, null, "test");
        try (FauxAgent agent = FauxAgent.connecter(port, cree.jeton())) {
            assertThat(agent.direBonjour(nom, "1.0.0")).isEqualTo(new MessageAgent.Bienvenue(10, false, 10));
        }
        assertThat(FauxAgent.refus("ws://localhost:" + port + FauxAgent.CHEMIN_COURT, cree.jeton())).isEqualTo(-1);
    }

    @Test
    void unJetonInconnuResteRefuse() throws Exception {
        assertThat(FauxAgent.refus(FauxAgent.url(port), "inconnu")).isEqualTo(401);
        assertThat(FauxAgent.refus(FauxAgent.url(port), null)).isEqualTo(401);
    }

    @Test
    void leRestResteProtege() {
        RestClient rest = RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port).build();
        assertThatThrownBy(() -> rest.get().uri("/api/v1/agents").retrieve().toBodilessEntity())
                .isInstanceOfSatisfying(HttpClientErrorException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(401));
    }
}
