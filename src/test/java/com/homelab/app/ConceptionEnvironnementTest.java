package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Brouillon et proposition de conception d'un environnement (#276), sécurité coupée (auteur = X-Operator). */
class ConceptionEnvironnementTest extends PlacementTestBase {

    @Test
    void brouillonPuisPropositionGroupee() throws Exception {
        Environment env = application("CONC-ENV");
        Chain a = chaine(env, "A");
        Chain b = chaine(env, "B");
        Chain ailleurs = chaine(application("CONC-AUTRE"), "C");
        String brouillon = "/api/v1/environments/" + env.getId() + "/draft";

        mvc.perform(get(brouillon).header("X-Operator", "alice")).andExpect(status().isNoContent());
        mvc.perform(post("/api/v1/environments/" + env.getId() + "/proposals").header("X-Operator", "alice"))
                .andExpect(status().isConflict());
        mvc.perform(put(brouillon).header("X-Operator", "alice").contentType("application/json").content("{\"state\":{}}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALIDE"));
        mvc.perform(put(brouillon).header("X-Operator", "alice").contentType("application/json")
                        .content("{\"baseVersion\":3,\"state\":{\"liens\":[{\"de\":\"A\",\"vers\":\"B\"}]}}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.baseVersion").value(3));
        mvc.perform(get(brouillon).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state.liens[0].vers").value("B"));
        mvc.perform(get(brouillon).header("X-Operator", "bob")).andExpect(status().isNoContent());

        // brouillons d'application d'alice : A (dans l'environnement) et C (ailleurs, non proposé)
        for (Chain c : new Chain[]{a, ailleurs}) {
            mvc.perform(put("/api/v1/chains/" + c.getId() + "/draft").header("X-Operator", "alice")
                            .contentType("application/json").content("{\"baseVersion\":" + version(c) + ",\"state\":{\"steps\":[]}}"))
                    .andExpect(status().isOk());
        }
        String reponse = mvc.perform(post("/api/v1/environments/" + env.getId() + "/proposals").header("X-Operator", "alice")
                        .contentType("application/json").content("{\"comment\":\"lien A vers B\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseVersion").value(3))
                .andExpect(jsonPath("$.state.liens[0].de").value("A"))
                .andExpect(jsonPath("$.applications", hasSize(1)))
                .andExpect(jsonPath("$.applications[0].chainId").value(a.getId()))
                .andExpect(jsonPath("$.applications[0].comment").value("lien A vers B"))
                .andReturn().getResponse().getContentAsString();
        Number pid = com.jayway.jsonpath.JsonPath.read(reponse, "$.id");

        mvc.perform(get("/api/v1/environments/" + env.getId() + "/proposals/" + pid).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.applications[0].status").value("PROPOSED"));
        mvc.perform(get("/api/v1/environments/" + ailleurs.getEnvironmentId() + "/proposals/" + pid))
                .andExpect(status().isNotFound());
        assertThat(auditLogRepository.findAll()).anyMatch(l -> "PROPOSE_ENVIRONMENT_DESIGN".equals(l.getAction())
                && ("environment " + env.getId()).equals(l.getTarget()));

        mvc.perform(delete(brouillon).header("X-Operator", "alice")).andExpect(status().isNoContent());
        mvc.perform(get(brouillon).header("X-Operator", "alice")).andExpect(status().isNoContent());
        assertThat(b.getId()).isNotNull();
    }
}
