package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.EnvironmentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Une application (chaîne) se crée dans un environnement sans désigner l'ancien regroupement : le regroupement de même code
 * que l'environnement est créé à la demande (ses droits existent alors, un droit « sur l'environnement » est donc déjà
 * possible pendant la transition).
 */
@SpringBootTest
@AutoConfigureMockMvc
class ChainSansApplicationTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired EnvironmentRepository environments;
    @Autowired ApplicationRepository applications;

    private Environment env(String code) {
        return environments.findAll().stream().filter(e -> e.getCode().equals(code)).findFirst().orElseGet(() -> {
            Environment e = new Environment();
            e.setCode(code);
            e.setDescription(code);
            return environments.save(e);
        });
    }

    @Test
    void creeSansApplicationIdEtReutiliseLeRegroupementDeLEnvironnement() throws Exception {
        Environment e = env("ENVNEUF");
        String corps = "{\"environmentId\":" + e.getId() + ",\"name\":\"première\"}";
        JsonNode a = json.readTree(mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON).content(corps))
                .andExpect(status().isOk()).andExpect(jsonPath("$.environmentId").value(e.getId())).andReturn()
                .getResponse().getContentAsString());
        assertThat(applications.findByCode("ENVNEUF")).isPresent();
        assertThat(a.at("/application/code").asText()).isEqualTo("ENVNEUF");
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + e.getId() + ",\"name\":\"seconde\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.application.code").value("ENVNEUF"));
        assertThat(applications.findAll().stream().filter(x -> x.getCode().equals("ENVNEUF"))).hasSize(1);
    }

    @Test
    void renommerSansApplicationId() throws Exception {
        Environment e = env("ENVREN");
        JsonNode c = json.readTree(mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                .content("{\"environmentId\":" + e.getId() + ",\"name\":\"avant\"}")).andReturn().getResponse().getContentAsString());
        mvc.perform(put("/api/v1/chains/" + c.get("id").asLong()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + e.getId() + ",\"name\":\"après\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("après"));
    }

    @Test
    void sansEnvironnementNiApplicationLEnvironnementAncienEstUtilise() throws Exception {
        mvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"sans-rien\"}"))
                .andExpect(status().isOk());
    }
}
