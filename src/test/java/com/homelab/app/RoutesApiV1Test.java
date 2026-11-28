package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Préfixe unique /api/v1 (#263) : l'ancien préfixe /api n'est plus servi et Swagger range chaque opération par domaine. */
@SpringBootTest
@AutoConfigureMockMvc
class RoutesApiV1Test {

    @Autowired MockMvc mvc;

    @Test
    void ancienPrefixeNonServi() throws Exception {
        mvc.perform(get("/api/v1/environments")).andExpect(status().isOk());
        mvc.perform(get("/api/environments")).andExpect(status().isNotFound());
        mvc.perform(get("/api/me")).andExpect(status().isNotFound());
    }

    @Test
    void swaggerSousApiV1EtGroupeParDomaine() throws Exception {
        String json = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode doc = new ObjectMapper().readTree(json);
        List<String> horsV1 = new ArrayList<>();
        List<String> sansDomaine = new ArrayList<>();
        doc.get("paths").properties().forEach(chemin -> {
            if (!chemin.getKey().startsWith("/api/v1/")) {
                horsV1.add(chemin.getKey());
            }
            chemin.getValue().properties().forEach(op -> {
                JsonNode tags = op.getValue().get("tags");
                // springdoc nomme « xxx-controller » une classe sans @Tag
                if (tags == null || tags.isEmpty() || tags.get(0).asText().endsWith("-controller")) {
                    sansDomaine.add(op.getKey() + " " + chemin.getKey());
                }
            });
        });
        assertThat(horsV1).isEmpty();
        assertThat(sansDomaine).isEmpty();
    }
}
