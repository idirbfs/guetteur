package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sécurité activée : seules les chaînes où l'auteur a {@code CHAINE:WRITE} figurent dans la liste de ses brouillons. */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class BrouillonsDroitsTest extends SubChainTestBase {

    private static final AtomicInteger N = new AtomicInteger();

    /** Décodeur de test sans Mockito : les requêtes passent par {@code jwt()}, jamais par un vrai jeton. */
    @TestBean
    JwtDecoder jwtDecoder;

    static JwtDecoder jwtDecoder() {
        return token -> {
            throw new BadJwtException("aucun jeton OIDC valide dans ce test");
        };
    }

    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;

    private RequestPostProcessor utilisateur(String sujet, String... codes) {
        return new DroitsDeTest(contexte).utilisateur(sujet, codes);
    }

    private void deposer(Chain c, RequestPostProcessor jeton) throws Exception {
        mvc.perform(put("/api/v1/chains/" + c.getId() + "/draft").with(jeton).contentType(MediaType.APPLICATION_JSON)
                .content("{\"baseVersion\":0,\"state\":{\"steps\":[],\"edges\":[]}}")).andExpect(status().isOk());
    }

    @Test
    void sansEcritureSurLaChaineLaLigneEstAbsente() throws Exception {
        String s = "BD" + N.incrementAndGet() + (System.nanoTime() % 100000);
        Environment a = app("W" + s);
        Environment b = app("R" + s);
        Chain ecrite = chain(a, "ecrite" + s);
        Chain lue = chain(b, "lue" + s);
        String sujet = "bd-" + s;
        // droits complets d'abord pour déposer les deux brouillons, puis écriture retirée sur la seconde application
        RequestPostProcessor complet = utilisateur(sujet, "W" + s + ":CHAINE:WRITE", "W" + s + ":CHAINE:READ",
                "R" + s + ":CHAINE:WRITE", "R" + s + ":CHAINE:READ");
        deposer(ecrite, complet);
        deposer(lue, complet);
        RequestPostProcessor reduit = utilisateur(sujet, "W" + s + ":CHAINE:WRITE", "W" + s + ":CHAINE:READ",
                "R" + s + ":CHAINE:READ");

        mvc.perform(get("/api/v1/brouillons").with(reduit)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].chainId").value(ecrite.getId()));
    }

    @Test
    void avecEcritureSurLApplicationLaLigneApparait() throws Exception {
        String s = "BD" + N.incrementAndGet() + (System.nanoTime() % 100000);
        Environment a = app("W" + s);
        Chain c = chain(a, "c" + s);
        RequestPostProcessor jeton = utilisateur("bd-" + s, "APP:" + c.getId() + ":CHAINE:WRITE", "APP:" + c.getId() + ":CHAINE:READ");
        deposer(c, jeton);

        mvc.perform(get("/api/v1/brouillons").with(jeton)).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].chainName").value("c" + s));
    }

    @Test
    void sansJeton401() throws Exception {
        mvc.perform(get("/api/v1/brouillons")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/brouillons")).andExpect(status().isUnauthorized());
    }
}
