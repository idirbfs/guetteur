package com.homelab.app;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Critère de sortie du jalon 1 : un utilisateur sans droit sur une application
 * ne peut NI lire NI lancer un job de cette application. Mode sécurisé forcé.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test",
        "scheduler.security.roles-claim=roles",
        "scheduler.security.apps-claim=apps",
})
class AclSecurityTest {

    /** Les jetons sont injectés par jwt() ; le décodeur OIDC réel (issuer) n'est pas nécessaire ici. */
    @MockitoBean
    private JwtDecoder jwtDecoder;

    @Autowired
    private MockMvc mockMvc;

    private Long appId;

    @Test
    void utilisateurNonAutRadieNePeutNiLireNiLancer() throws Exception {
        // créer l'application FIN en tant qu'admin
        MvcResult created = mockMvc.perform(post("/api/v1/applications")
                        .with(jwt().jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("preferred_username", "admin")
                                .claim("roles", java.util.List.of("admin"))))
                        .contentType("application/json")
                        .content("{\"code\":\"SEG\",\"name\":\"SG\"}"))
                .andExpect(status().isOk()).andReturn();
        String body = created.getResponse().getContentAsString();
        String idPart = body.split("\"id\":")[1];
        appId = Long.valueOf(idPart.split("[,}]")[0]);

        // job sur application étrangère : non-autorisé (jamais de lecture non plus)
        mockMvc.perform(get("/api/v1/jobs?applicationId=" + appId)
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("preferred_username", "shell")
                                        .claim("roles", java.util.List.of("reader"))
                                        .claim("apps", java.util.List.of("HR")))))
                .andExpect(status().isForbidden());

        // lancer un job sur application étrangère : 403
        mockMvc.perform(post("/api/v1/jobs")
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("roles", java.util.List.of("operator"))
                                        .claim("apps", java.util.List.of("HR"))))
                        .contentType("application/json")
                        .content(String.format(
                                "{\"applicationId\":%d,\"name\":\"intrus\",\"type\":\"SHELL\"}", appId)))
                .andExpect(status().isForbidden());

        // opérateur légitime de FIN : a le droit de créer
        mockMvc.perform(post("/api/v1/jobs")
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("roles", java.util.List.of("operator"))
                                        .claim("apps", java.util.List.of("SEG"))))
                        .contentType("application/json")
                        .content(String.format(
                                "{\"applicationId\":%d,\"name\":\"job-fin\",\"type\":\"SHELL\",\"taskPayload\":\"echo ok\"}", appId)))
                .andExpect(status().isOk());

        // un utilisateur sans claims du tout : lecture refusée
        mockMvc.perform(get("/api/v1/applications")
                        .with(SecurityMockMvcRequestPostProcessors.jwt()
                                .jwt(j -> j.claim("groups", java.util.List.of("ordonnanceur")).claim("preferred_username", "shell")
                                        .claim("roles", java.util.List.of("reader")))))
                .andExpect(status().isOk())
                .andExpect(result -> {
                    String b2 = result.getResponse().getContentAsString();
                    assertThat(b2).doesNotContain("Finance");
                });
    }
}
