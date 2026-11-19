package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sorties déclarées d'un job : écran Jobs (création, modification, effacement, refus des noms invalides). */
@SpringBootTest
@AutoConfigureMockMvc
class SortiesJobApiTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    @Autowired MockMvc mockMvc;

    private Map<String, Object> job(long chaineId, String sorties) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("chainId", chaineId);
        m.put("name", "sorties-" + System.nanoTime());
        m.put("type", "HTTP");
        m.put("taskPayload", "http://localhost/x");
        if (sorties != null) {
            m.put("sorties", sorties);
        }
        return m;
    }

    @Test
    void creerModifierEffacerEtRefuserLesNomsInvalides() throws Exception {
        long app = MAPPER.readTree(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content("{\"code\":\"SJ" + System.nanoTime() % 100000 + "\",\"name\":\"n\"}")).andReturn()
                .getResponse().getContentAsString()).get("id").asLong();
        long chaine = MAPPER.readTree(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content("{\"applicationId\":" + app + ",\"name\":\"chaine-sorties\"}")).andReturn()
                .getResponse().getContentAsString()).get("id").asLong();

        String cree = mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(chaine, "ID=data.id"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sorties").value("ID=data.id"))
                .andReturn().getResponse().getContentAsString();
        long id = MAPPER.readTree(cree).get("id").asLong();

        // absent : inchangé
        mockMvc.perform(put("/api/v1/jobs/" + id).contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(chaine, null))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sorties").value("ID=data.id"));
        // vide : effacé
        mockMvc.perform(put("/api/v1/jobs/" + id).contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(chaine, ""))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.sorties").doesNotExist());
        // noms réservés ou mal formés : 400
        mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(chaine, "PATH=a"))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(chaine, "pas une ligne"))))
                .andExpect(status().isBadRequest());
    }
}
