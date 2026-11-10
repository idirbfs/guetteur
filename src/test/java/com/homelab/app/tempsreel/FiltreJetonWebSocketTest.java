package com.homelab.app.tempsreel;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;

/** Le jeton en paramètre devient un en-tête et disparaît de la requête vue ensuite ; rien d'autre n'est touché. */
class FiltreJetonWebSocketTest {

    private final FiltreJetonWebSocket filtre = new FiltreJetonWebSocket();

    private static MockHttpServletRequest ouverture(String chemin, String requete) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", chemin);
        r.addHeader("Upgrade", "websocket");
        r.addHeader("Connection", "Upgrade");
        r.setQueryString(requete);
        if (requete != null) {
            for (String paire : requete.split("&")) {
                String[] kv = paire.split("=", 2);
                r.addParameter(kv[0], kv.length > 1 ? kv[1] : "");
            }
        }
        return r;
    }

    private HttpServletRequest filtrer(MockHttpServletRequest requete, MockHttpServletResponse reponse) throws Exception {
        MockFilterChain chaine = new MockFilterChain();
        filtre.doFilter(requete, reponse, chaine);
        return (HttpServletRequest) chaine.getRequest();
    }

    @Test
    void leJetonPasseEnEnTeteEtDisparaitDeLaRequete() throws Exception {
        for (String chemin : new String[]{"/api/v1/ws/events", "/api/ws/events"}) {
            HttpServletRequest vue = filtrer(ouverture(chemin, "access_token=abc.def&autre=1"),
                    new MockHttpServletResponse());
            assertThat(vue.getHeader("Authorization")).isEqualTo("Bearer abc.def");
            assertThat(Collections.list(vue.getHeaders("authorization"))).containsExactly("Bearer abc.def");
            assertThat(Collections.list(vue.getHeaderNames())).contains("Authorization");
            assertThat(vue.getQueryString()).isEqualTo("autre=1").doesNotContain("abc");
            assertThat(vue.getParameter("access_token")).isNull();
            assertThat(vue.getParameterValues("access_token")).isNull();
            assertThat(vue.getParameterMap()).doesNotContainKey("access_token").containsKey("autre");
            assertThat(Collections.list(vue.getParameterNames())).containsExactly("autre");
        }
    }

    @Test
    void sansAutreParametreLaRequeteNAPlusDeChaineDeRequete() throws Exception {
        HttpServletRequest vue = filtrer(ouverture("/api/v1/ws/events", "access_token=abc"), new MockHttpServletResponse());
        assertThat(vue.getQueryString()).isNull();
        assertThat(vue.getHeader("Authorization")).isEqualTo("Bearer abc");
    }

    @Test
    void leNomDuParametreEstDecode() throws Exception {
        HttpServletRequest vue = filtrer(ouverture("/api/v1/ws/events", "access%5Ftoken=abc%2Bdef"),
                new MockHttpServletResponse());
        assertThat(vue.getHeader("Authorization")).isEqualTo("Bearer abc+def");
        assertThat(vue.getQueryString()).isNull();
    }

    @Test
    void unEnTeteReelAPriorite() throws Exception {
        MockHttpServletRequest requete = ouverture("/api/v1/ws/events", "access_token=param");
        requete.addHeader("Authorization", "Bearer entete");
        HttpServletRequest vue = filtrer(requete, new MockHttpServletResponse());
        assertThat(vue.getHeader("Authorization")).isEqualTo("Bearer entete");
        assertThat(vue.getQueryString()).as("le paramètre est tout de même retiré").isNull();
    }

    @Test
    void unParametreRepeteOuVideEstRefuse() throws Exception {
        MockHttpServletResponse double_ = new MockHttpServletResponse();
        filtrer(ouverture("/api/v1/ws/events", "access_token=a&access_token=b"), double_);
        assertThat(double_.getStatus()).isEqualTo(400);

        MockHttpServletResponse vide = new MockHttpServletResponse();
        filtrer(ouverture("/api/v1/ws/events", "access_token="), vide);
        assertThat(vide.getStatus()).isEqualTo(400);
    }

    @Test
    void lesAutresRequetesNeSontJamaisTouchees() throws Exception {
        // autre route
        HttpServletRequest rest = filtrer(ouverture("/api/v1/chains", "access_token=abc"), new MockHttpServletResponse());
        assertThat(rest.getHeader("Authorization")).isNull();
        assertThat(rest.getQueryString()).isEqualTo("access_token=abc");
        // route du canal sans ouverture WebSocket
        MockHttpServletRequest sansUpgrade = new MockHttpServletRequest("GET", "/api/v1/ws/events");
        sansUpgrade.setQueryString("access_token=abc");
        HttpServletRequest brut = filtrer(sansUpgrade, new MockHttpServletResponse());
        assertThat(brut.getHeader("Authorization")).isNull();
        // autre méthode
        MockHttpServletRequest post = ouverture("/api/v1/ws/events", "access_token=abc");
        post.setMethod("POST");
        assertThat(filtrer(post, new MockHttpServletResponse()).getHeader("Authorization")).isNull();
    }
}
