package com.homelab.app;

import com.homelab.app.domain.Application;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sécurité désactivée (défaut) : aucun droit n'est exigé, créer un job SHELL reste permis. */
class DroitExecutionCodeDesactiveTest extends SubChainTestBase {

    @Autowired MockMvc mvc;

    @Test
    void creerUnJobShellSansSecuriteReste200() throws Exception {
        Application a = app("XC-OFF");
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                .content("{\"chainId\":" + JobsDeTest.chaineNommee(chainRepository, a, "chaine-xc").getId() + ",\"name\":\"s\",\"type\":\"SHELL\",\"taskPayload\":\"id\"}"))
                .andExpect(status().isOk());
    }
}
