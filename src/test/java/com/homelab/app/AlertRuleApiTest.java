package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.repository.AlertRuleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des règles d'alerte d'une chaîne : valeurs par défaut, création/mise à jour, validation, suppression. */
@SpringBootTest
@AutoConfigureMockMvc
class AlertRuleApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mvc;
    @Autowired AlertRuleRepository ruleRepository;

    @Test
    void valeursParDefautSansRegle() throws Exception {
        Long chainId = nouvelleChaine();
        mvc.perform(get("/api/v1/chains/" + chainId + "/alert-rule"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.chainId").value(chainId))
                // comportement effectif sans règle : les échecs partent vers le webhook global
                .andExpect(jsonPath("$.onFailure").value(true))
                .andExpect(jsonPath("$.onOverrun").value(false))
                .andExpect(jsonPath("$.overrunFactor").value(2.0))
                .andExpect(jsonPath("$.webhookUrl").isEmpty())
                .andExpect(jsonPath("$.configured").value(false));
        assertThat(ruleRepository.findById(chainId)).as("un GET ne crée pas de règle").isEmpty();
    }

    @Test
    void creationPuisMiseAJour() throws Exception {
        Long chainId = nouvelleChaine();
        mvc.perform(put("/api/v1/chains/" + chainId + "/alert-rule").contentType("application/json")
                        .content(json(Map.of("onFailure", true, "onOverrun", true, "overrunFactor", 3.5,
                                "webhookUrl", "https://hooks.example.org/alerte"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.onFailure").value(true))
                .andExpect(jsonPath("$.overrunFactor").value(3.5));
        mvc.perform(get("/api/chains/" + chainId + "/alert-rule"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.onFailure").value(true))
                .andExpect(jsonPath("$.onOverrun").value(true))
                .andExpect(jsonPath("$.overrunFactor").value(3.5))
                .andExpect(jsonPath("$.webhookUrl").value("https://hooks.example.org/alerte"));

        // mise à jour (double préfixe) ; facteur absent -> 2.0 ; webhook vide -> null (repli global)
        mvc.perform(put("/api/chains/" + chainId + "/alert-rule").contentType("application/json")
                        .content("{\"onFailure\":false,\"onOverrun\":true,\"webhookUrl\":\"  \"}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/v1/chains/" + chainId + "/alert-rule"))
                .andExpect(jsonPath("$.configured").value(true))
                .andExpect(jsonPath("$.onFailure").value(false))
                .andExpect(jsonPath("$.onOverrun").value(true))
                .andExpect(jsonPath("$.overrunFactor").value(2.0))
                .andExpect(jsonPath("$.webhookUrl").isEmpty());
        assertThat(ruleRepository.count()).isPositive();
    }

    @Test
    void facteurHorsBornesRefuse() throws Exception {
        Long chainId = nouvelleChaine();
        for (String facteur : new String[]{"0.9", "100.1", "-1", "1.25"}) {
            mvc.perform(put("/api/v1/chains/" + chainId + "/alert-rule").contentType("application/json")
                            .content("{\"onOverrun\":true,\"overrunFactor\":" + facteur + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("facteur")));
        }
        for (String facteur : new String[]{"1.0", "100.0"}) {
            mvc.perform(put("/api/v1/chains/" + chainId + "/alert-rule").contentType("application/json")
                            .content("{\"onOverrun\":true,\"overrunFactor\":" + facteur + "}"))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void webhookInvalideRefuse() throws Exception {
        Long chainId = nouvelleChaine();
        String[] invalides = {"ftp://hooks.example.org/x", "pas une url", "http://", "hooks.example.org/x",
                "https://hooks.example.org/" + "a".repeat(500)};
        for (String url : invalides) {
            mvc.perform(put("/api/v1/chains/" + chainId + "/alert-rule").contentType("application/json")
                            .content(json(Map.of("onFailure", true, "webhookUrl", url))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error", containsString("webhook")));
        }
        assertThat(ruleRepository.findById(chainId)).isEmpty();
    }

    @Test
    void chaineInconnue() throws Exception {
        mvc.perform(get("/api/v1/chains/999999/alert-rule")).andExpect(status().isNotFound());
        mvc.perform(put("/api/v1/chains/999999/alert-rule").contentType("application/json")
                .content("{\"onFailure\":true}")).andExpect(status().isNotFound());
    }

    @Test
    void suppressionDeChaineSupprimeLaRegle() throws Exception {
        Long chainId = nouvelleChaine();
        mvc.perform(put("/api/v1/chains/" + chainId + "/alert-rule").contentType("application/json")
                .content("{\"onFailure\":true}")).andExpect(status().isOk());
        assertThat(ruleRepository.findById(chainId)).isPresent();

        mvc.perform(delete("/api/v1/chains/" + chainId)).andExpect(status().isOk());

        assertThat(ruleRepository.findById(chainId)).isEmpty();
        mvc.perform(get("/api/v1/chains/" + chainId + "/alert-rule")).andExpect(status().isNotFound());
    }

    @Test
    void suppressionDeChaineSansRegle() throws Exception {
        Long chainId = nouvelleChaine();
        mvc.perform(delete("/api/v1/chains/" + chainId)).andExpect(status().isOk());
    }

    private Long nouvelleChaine() throws Exception {
        String code = "ALERT-API-" + SEQ.incrementAndGet();
        Long appId = id(mvc.perform(post("/api/v1/environments").contentType("application/json")
                .content(json(Map.of("code", code, "name", code)))).andExpect(status().isOk()).andReturn());
        return id(mvc.perform(post("/api/v1/chains").contentType("application/json")
                        .content(json(Map.of("environmentId", appId, "name", "chaine-" + code))))
                .andExpect(status().isOk()).andReturn());
    }

    private static String json(Object o) throws Exception {
        return MAPPER.writeValueAsString(o);
    }

    private static Long id(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("id").asLong();
    }
}
