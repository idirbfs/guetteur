package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sécurité désactivée, aucun administrateur initial : la règle « dernier ADMIN » s'applique. Base H2 propre à cette classe
 * (les autres classes partagent la base de test par défaut, et ses détenteurs d'ADMIN).
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:dernieradmin;DB_CLOSE_DELAY=-1;MODE=PostgreSQL")
class AdministrationDernierAdminTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationContext contexte;

    @Test
    void dernierAdmin409() throws Exception {
        DroitsDeTest droits = new DroitsDeTest(contexte);
        droits.administrateur("a1");
        droits.administrateur("a2");
        long a1 = id("a1");
        long a2 = id("a2");
        // deux détenteurs : on peut en retirer un
        mvc.perform(put("/api/v1/admin/utilisateurs/" + a1 + "/profils").contentType(MediaType.APPLICATION_JSON)
                .content("{\"profils\":[]}")).andExpect(status().isOk());
        // le dernier : refusé
        mvc.perform(put("/api/v1/admin/utilisateurs/" + a2 + "/profils").contentType(MediaType.APPLICATION_JSON)
                .content("{\"profils\":[]}")).andExpect(status().isConflict());
    }

    @Test
    void meSecuriteDesactivee() throws Exception {
        mvc.perform(get("/api/v1/me")).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.identifiant").value("homelab"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.profils[0]").value("ADMIN"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.droits[?(@ == 'GLOBAL:ADMINISTRATION:WRITE')]").exists())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.consoleUtilisateursUrl").doesNotExist());
        mvc.perform(get("/api/v1/config/securite")).andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.enabled").value(false));
    }

    private long id(String identifiant) throws Exception {
        JsonNode liste = json.readTree(mvc.perform(get("/api/v1/admin/utilisateurs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
        for (JsonNode u : liste) {
            if (identifiant.equals(u.get("identifiant").asText())) return u.get("id").asLong();
        }
        throw new AssertionError(identifiant);
    }
}
