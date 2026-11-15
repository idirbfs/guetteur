package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ACL : la cible d'une sous-chaîne peut être dans une autre application, à condition que l'auteur de la
 * conception puisse y opérer. Cible inconnue et cible interdite donnent le même refus (pas de sondage).
 */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test", "scheduler.security.roles-claim=roles",
        "scheduler.security.apps-claim=apps"})
class SubChainAclTest extends SubChainTestBase {

    /** Les jetons sont injectés par jwt() ; le décodeur OIDC réel n'est pas nécessaire. */
    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void cibleDansUneApplicationNonAutoriseeRefuseeSansRevelerSonExistence() throws Exception {
        Application a1 = app("SCA-1");
        Application a2 = app("SCA-2");
        Chain secrete = chain(a2, "chaine-secrete");
        Chain parent = chain(a1, "parent");

        String interdite = publier(parent, 0, a1, payload(secrete), List.of("SCA-1"), "operator")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s"))
                .andExpect(jsonPath("$.problems[0].field").value("job.taskPayload"))
                .andReturn().getResponse().getContentAsString();
        String inconnue = publier(parent, 0, a1, "{\"chainId\": 987654321}", List.of("SCA-1"), "operator")
                .andExpect(status().isBadRequest())
                .andReturn().getResponse().getContentAsString();

        assertThat(interdite).contains("introuvable ou application non autorisée").doesNotContain("chaine-secrete");
        assertThat(inconnue).contains("introuvable ou application non autorisée");
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(parent.getId())).isEmpty();
    }

    @Test
    void cibleParNomDansUneApplicationNonAutoriseeEstAussiRefusee() throws Exception {
        Application a1 = app("SCA-N1");
        Application a2 = app("SCA-N2");
        chain(a2, "dwh-nuit");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, "{\"chain\": \"dwh-nuit\", \"application\": \"SCA-N2\"}", List.of("SCA-N1"), "operator")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message")
                        .value(org.hamcrest.Matchers.containsString("introuvable ou application non autorisée")));
    }

    @Test
    void operateurDesDeuxApplicationsPeutChainer() throws Exception {
        Application a1 = app("SCA-OK1");
        Application a2 = app("SCA-OK2");
        Chain cible = chain(a2, "cible");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, payload(cible), List.of("SCA-OK1", "SCA-OK2"), "operator").andExpect(status().isOk());
    }

    @Test
    void administrateurPeutChainerEntreApplications() throws Exception {
        Application a1 = app("SCA-AD1");
        Application a2 = app("SCA-AD2");
        Chain cible = chain(a2, "cible");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, payload(cible), List.of(), "admin").andExpect(status().isOk());
    }

    @Test
    void lecteurDeLaCibleNeSuffitPas() throws Exception {
        // le rôle operator/admin est exigé en plus du droit sur l'application : un reader ne publie rien
        Application a1 = app("SCA-RD1");
        Application a2 = app("SCA-RD2");
        Chain cible = chain(a2, "cible");
        Chain parent = chain(a1, "parent");

        publier(parent, 0, a1, payload(cible), List.of("SCA-RD1", "SCA-RD2"), "reader").andExpect(status().isForbidden());
    }

    @Test
    void creationDeJobSubChainVersUneApplicationInterditeEstRefusee() throws Exception {
        Application a1 = app("SCA-J1");
        Application a2 = app("SCA-J2");
        Chain secrete = chain(a2, "secrete");

        mvc.perform(post("/api/v1/jobs").with(jwt().jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("roles", List.of("operator"))
                                .claim("apps", List.of("SCA-J1"))))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("applicationId", a1.getId(), "name", "sc",
                                "type", "SUB_CHAIN", "taskPayload", payload(secrete)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("introuvable ou application")));
    }

    private ResultActions publier(Chain chain, long version, Application app, String payload, List<String> apps,
                                  String role) throws Exception {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("applicationId", app.getId());
        champs.put("name", "job-s");
        champs.put("type", "SUB_CHAIN");
        champs.put("taskPayload", payload);
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("steps", List.of(Map.of("ref", "s", "name", "lancer", "job", Map.of("fields", champs))));
        corps.put("dependencies", List.of());
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .with(jwt().jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("preferred_username", "bob").claim("roles", List.of(role))
                        .claim("apps", apps)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }
}
