package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Un job appartient à une seule application (chaîne) : création, changement de chaîne, étapes, listes, suppression. */
@SpringBootTest
@AutoConfigureMockMvc
class JobsParChaineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mvc;

    private JsonNode post(String url, Map<String, Object> corps) throws Exception {
        return MAPPER.readTree(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url)
                        .contentType("application/json").content(MAPPER.writeValueAsString(corps)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private long chaine(long app, String nom) throws Exception {
        return post("/api/v1/chains", Map.of("environmentId", app, "name", nom)).get("id").asLong();
    }

    private Map<String, Object> job(Long chainId, String nom) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        if (chainId != null) {
            m.put("chainId", chainId);
        }
        m.put("name", nom);
        m.put("type", "SHELL");
        m.put("taskPayload", "true");
        return m;
    }

    @Test
    void creationExigeUneChaineEtExposeChainId() throws Exception {
        long app = post("/api/v1/environments", Map.of("code", "JPC1")).get("id").asLong();
        long c1 = chaine(app, "c1");

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/jobs")
                        .contentType("application/json").content(MAPPER.writeValueAsString(job(null, "sans"))))
                .andExpect(status().isBadRequest());

        JsonNode cree = post("/api/v1/jobs", job(c1, "j1"));
        assertThat(cree.get("chainId").asLong()).isEqualTo(c1);
        assertThat(cree.has("application")).isFalse();
        assertThat(cree.has("environmentId")).isFalse(); // le job n'expose que son application (chainId)

        // nom unique par application, insensible à la casse
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/jobs")
                        .contentType("application/json").content(MAPPER.writeValueAsString(job(c1, "J1"))))
                .andExpect(status().isConflict());
        // mais autorisé dans une autre application
        long c2 = chaine(app, "c2");
        post("/api/v1/jobs", job(c2, "j1"));
    }

    @Test
    void unJobNeChangePasDeChaine() throws Exception {
        long app = post("/api/v1/environments", Map.of("code", "JPC2")).get("id").asLong();
        long c1 = chaine(app, "c1");
        long c2 = chaine(app, "c2");
        long id = post("/api/v1/jobs", job(c1, "j1")).get("id").asLong();

        mvc.perform(put("/api/v1/jobs/" + id).contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(c2, "j1"))))
                .andExpect(status().isBadRequest());
        // chainId identique ou absent : modification normale
        mvc.perform(put("/api/v1/jobs/" + id).contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(c1, "j1-renomme"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.chainId").value(c1));
        mvc.perform(put("/api/v1/jobs/" + id).contentType("application/json")
                        .content(MAPPER.writeValueAsString(job(null, "j1-bis"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.chainId").value(c1));
    }

    @Test
    void uneEtapeNeVisePasUnJobDUneAutreChaine() throws Exception {
        long app = post("/api/v1/environments", Map.of("code", "JPC3")).get("id").asLong();
        long c1 = chaine(app, "c1");
        long c2 = chaine(app, "c2");
        long jobC1 = post("/api/v1/jobs", job(c1, "j1")).get("id").asLong();
        long jobC2 = post("/api/v1/jobs", job(c2, "j2")).get("id").asLong();

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/chains/" + c1 + "/steps")
                        .contentType("application/json").content("{\"jobId\":" + jobC2 + ",\"name\":\"e\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/chains/" + c1 + "/steps")
                        .contentType("application/json").content("{\"jobId\":" + jobC1 + ",\"name\":\"e\"}"))
                .andExpect(status().isOk());
        // conception : même règle (400 sur job.id)
        mvc.perform(put("/api/v1/chains/" + c1 + "/design").contentType("application/json")
                        .content("{\"version\":1,\"steps\":[{\"ref\":\"a\",\"name\":\"A\",\"job\":{\"id\":" + jobC2 + "}}],"
                                + "\"dependencies\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.id"));
    }

    @Test
    void listesParChaineEtParEnvironnementEtSuppressionAvecLaChaine() throws Exception {
        long app = post("/api/v1/environments", Map.of("code", "JPC4")).get("id").asLong();
        long c1 = chaine(app, "c1");
        long c2 = chaine(app, "c2");
        post("/api/v1/jobs", job(c1, "a1"));
        post("/api/v1/jobs", job(c1, "a2"));
        long autre = post("/api/v1/jobs", job(c2, "b1")).get("id").asLong();

        mvc.perform(get("/api/v1/jobs").param("chainId", String.valueOf(c1)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        mvc.perform(get("/api/v1/jobs").param("page", "0").param("chainId", String.valueOf(c2)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));

        mvc.perform(delete("/api/v1/chains/" + c1)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/jobs").param("chainId", String.valueOf(c1))).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/jobs/" + autre)).andExpect(status().isOk());
    }
}
