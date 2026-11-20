package com.homelab.app.runs;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Limites des paramètres de la page Runs : période (400 jours) et taille des listes de filtres (200 valeurs). */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-limites"})
class LimitesFiltresRunsTest {

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired MockMvc mvc;

    private RequestPostProcessor admin() {
        return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt()
                .jwt(j -> j.subject("chef-limites").claim("preferred_username", "chef-limites")
                        .claim("groups", java.util.List.of("ordonnanceur")));
    }

    private static String periode(long jours) {
        Instant au = Instant.parse("2032-03-01T10:00:00Z");
        return "du=" + au.minusSeconds(jours * 86400) + "&au=" + au;
    }

    @Test
    void periodeDePlusDe400JoursRefusee() throws Exception {
        for (String route : new String[]{"/api/v1/runs/statistiques", "/api/v1/runs"}) {
            mvc.perform(get(route + "?" + periode(401)).with(admin())).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").exists());
            mvc.perform(get(route + "?" + periode(400)).with(admin())).andExpect(status().isOk());
        }
    }

    @Test
    void listeDeFiltresDePlusDe200ValeursRefusee() throws Exception {
        String trop = IntStream.rangeClosed(1, 201).mapToObj(String::valueOf).collect(Collectors.joining(","));
        String limite = IntStream.rangeClosed(1, 200).mapToObj(String::valueOf).collect(Collectors.joining(","));
        for (String nom : new String[]{"chaines", "jobs", "agents"}) {
            mvc.perform(get("/api/v1/runs/statistiques?" + nom + "=" + trop).with(admin())).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").exists());
            mvc.perform(get("/api/v1/runs?" + nom + "=" + trop).with(admin())).andExpect(status().isBadRequest());
            mvc.perform(get("/api/v1/runs?" + nom + "=" + limite).with(admin())).andExpect(status().isOk());
        }
        mvc.perform(get("/api/v1/runs?environnements=" + trop.replace(",", "A,") + "A").with(admin())).andExpect(status().isBadRequest());
    }
}
