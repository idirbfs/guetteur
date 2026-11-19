package com.homelab.app;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Pagination, tri par nom et recherche de GET /jobs ; sans « page », l'ancien format (tableau) est conservé. */
@SpringBootTest
@AutoConfigureMockMvc
class JobPaginationTest {

    @Autowired MockMvc mockMvc;

    private long appId;
    private long chainId;
    private String suffixe;

    @BeforeEach
    void preparer() throws Exception {
        suffixe = String.valueOf(System.nanoTime());
        String json = mockMvc.perform(post("/api/v1/applications").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"PG" + suffixe + "\",\"name\":\"Pagination\"}"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
        appId = Long.parseLong(json.replaceAll(".*\"id\":(\\d+).*", "$1"));
        String chaine = mockMvc.perform(post("/api/v1/chains").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + appId + ",\"name\":\"chaine-pagination\"}"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
        chainId = Long.parseLong(chaine.replaceAll("(?s)^\\{\"id\":(\\d+).*", "$1"));
        for (int i = 0; i < 60; i++) {
            creer(String.format("job-%02d", i), "description normale");
        }
        creer("Sauvegarde-nocturne", "export des données");
    }

    private void creer(String nom, String description) throws Exception {
        mockMvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"chainId\":" + chainId + ",\"name\":\"" + nom + "\",\"description\":\"" + description
                                + "\",\"type\":\"SHELL\",\"taskPayload\":\"true\"}"))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    void paginePuisTriParNom() throws Exception {
        mockMvc.perform(get("/api/v1/jobs?page=0&size=50&chainId=" + chainId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(50))
                .andExpect(jsonPath("$.total").value(61))
                .andExpect(jsonPath("$.items[0].name").value("job-00"));
        mockMvc.perform(get("/api/jobs?page=1&size=50&chainId=" + chainId))
                .andExpect(jsonPath("$.items.length()").value(11))
                .andExpect(jsonPath("$.items[10].name").value("Sauvegarde-nocturne"));
        mockMvc.perform(get("/api/v1/jobs?page=0&size=100000&chainId=" + chainId))
                .andExpect(jsonPath("$.size").value(200));
    }

    @Test
    void chercheDansLeNomEtLaDescriptionSansCasse() throws Exception {
        mockMvc.perform(get("/api/v1/jobs?page=0&chainId=" + chainId + "&q=NOCTURNE"))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/v1/jobs?page=0&chainId=" + chainId + "&q=export"))
                .andExpect(jsonPath("$.total").value(1));
        mockMvc.perform(get("/api/v1/jobs?page=0&chainId=" + chainId + "&q=job-1"))
                .andExpect(jsonPath("$.total").value(10));
        mockMvc.perform(get("/api/v1/jobs?page=0&chainId=" + chainId + "&q=introuvable"))
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void parametresInvalidesRefuses() throws Exception {
        mockMvc.perform(get("/api/v1/jobs?page=-1")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/jobs?page=0&size=0")).andExpect(status().isBadRequest());
    }

    @Test
    void sansPageAncienFormatTableau() throws Exception {
        mockMvc.perform(get("/api/v1/jobs?chainId=" + chainId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(61));
    }

    @Test
    void lesJobsDesignesParIdSontRenvoyesSansLireLeCatalogue() throws Exception {
        String json = mockMvc.perform(get("/api/v1/jobs?page=0&size=2&chainId=" + chainId)).andReturn().getResponse().getContentAsString();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"id\":(\\d+)").matcher(json);
        m.find();
        String id1 = m.group(1);
        mockMvc.perform(get("/api/v1/jobs?ids=" + id1 + ",999999999"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(Long.parseLong(id1)));
    }
}
