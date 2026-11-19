package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Propositions de mise en production (sécurité coupée : l'auteur vient de X-Operator). */
@SpringBootTest
@AutoConfigureMockMvc
class PropositionTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;

    private Chain chaine(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("c-" + code);
        return chainRepository.save(c);
    }

    private static final String ETAT = "{\"baseVersion\":0,\"comment\":\"prête\",\"state\":{\"steps\":[],\"edges\":[],\"nextNew\":1}}";

    private long proposer(Chain c, String qui) throws Exception {
        String r = mvc.perform(post("/api/v1/chains/" + c.getId() + "/proposals").header("X-Operator", qui)
                        .contentType(MediaType.APPLICATION_JSON).content(ETAT))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andExpect(jsonPath("$.author").value(qui))
                .andReturn().getResponse().getContentAsString();
        return json.readTree(r).get("id").asLong();
    }

    @Test
    void proposerListerEtLire() throws Exception {
        Chain c = chaine("PR-LIRE");
        long id = proposer(c, "alice");
        mvc.perform(get("/api/v1/chains/" + c.getId() + "/proposals").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].comment").value("prête")).andExpect(jsonPath("$[0].stale").value(false))
                .andExpect(jsonPath("$[0].state").doesNotExist());
        mvc.perform(get("/api/v1/proposals/" + id).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.state.nextNew").value(1))
                .andExpect(jsonPath("$.chainName").value("c-PR-LIRE")).andExpect(jsonPath("$.applicationCode").value("PR-LIRE"));
        mvc.perform(get("/api/v1/proposals")).andExpect(status().isOk());
    }

    @Test
    void uneSeulePropositionActiveParAuteur() throws Exception {
        Chain c = chaine("PR-UNE");
        long premiere = proposer(c, "alice");
        long seconde = proposer(c, "alice");
        mvc.perform(get("/api/v1/proposals/" + premiere).header("X-Operator", "alice")).andExpect(jsonPath("$.status").value("WITHDRAWN"));
        mvc.perform(get("/api/v1/proposals/" + seconde).header("X-Operator", "alice")).andExpect(jsonPath("$.status").value("PROPOSED"));
    }

    @Test
    void auteurRetireSaProposition_unAutreNePeutPas() throws Exception {
        Chain c = chaine("PR-RETRAIT");
        long id = proposer(c, "alice");
        mvc.perform(post("/api/v1/proposals/" + id + "/withdraw").header("X-Operator", "bob")).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/proposals/" + id + "/withdraw").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WITHDRAWN"));
        mvc.perform(post("/api/v1/proposals/" + id + "/withdraw").header("X-Operator", "alice")).andExpect(status().isConflict());
    }

    @Test
    void refusAvecMotifObligatoire() throws Exception {
        Chain c = chaine("PR-REFUS");
        long id = proposer(c, "alice");
        mvc.perform(post("/api/v1/proposals/" + id + "/reject").header("X-Operator", "bob")
                .contentType(MediaType.APPLICATION_JSON).content("{\"comment\":\" \"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/proposals/" + id + "/reject").header("X-Operator", "bob")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"comment\":\"manque un test\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.decidedBy").value("bob")).andExpect(jsonPath("$.decisionComment").value("manque un test"));
    }

    @Test
    void corpsInvalide() throws Exception {
        Chain c = chaine("PR-KO");
        for (String corps : List.of("{\"state\":{}}", "{\"baseVersion\":0}", "{\"baseVersion\":0,\"state\":[1]}")) {
            mvc.perform(post("/api/v1/chains/" + c.getId() + "/proposals").contentType(MediaType.APPLICATION_JSON).content(corps))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/v1/chains/999999/proposals").contentType(MediaType.APPLICATION_JSON).content(ETAT)).andExpect(status().isNotFound());
    }

    @Test
    void publierDepuisUneProposition_laMarquePubliee() throws Exception {
        Chain c = chaine("PR-PUB");
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, c.getApplication()));
        j.setName("j-PR-PUB");
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j = jobRepository.save(j);
        long id = proposer(c, "alice");
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "a");
        etape.put("name", "A");
        etape.put("job", Map.of("id", j.getId()));
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 0);
        corps.put("steps", List.of(etape));
        corps.put("dependencies", List.of());
        publier(c, id, corps).andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(get("/api/v1/proposals/" + id).header("X-Operator", "alice"))
                .andExpect(jsonPath("$.status").value("PUBLISHED")).andExpect(jsonPath("$.publishedVersion").value(1))
                .andExpect(jsonPath("$.decidedBy").value("bob"));
        corps.put("version", 1);
        publier(c, id, corps).andExpect(status().isConflict());
    }

    @Test
    void publicationRefuseeLaisseLaPropositionEnAttente() throws Exception {
        Chain c = chaine("PR-ECHEC");
        long id = proposer(c, "alice");
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 99);
        corps.put("steps", List.of());
        corps.put("dependencies", List.of());
        publier(c, id, corps).andExpect(status().is4xxClientError());
        mvc.perform(get("/api/v1/proposals/" + id).header("X-Operator", "alice")).andExpect(jsonPath("$.status").value("PROPOSED"));
    }

    @Test
    void propositionPerimeeApresUnePublication() throws Exception {
        Chain c = chaine("PR-STALE");
        long id = proposer(c, "alice");
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 0);
        corps.put("steps", List.of());
        corps.put("dependencies", List.of());
        mvc.perform(put("/api/v1/chains/" + c.getId() + "/design").header("X-Operator", "bob")
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps))).andExpect(status().isOk());
        mvc.perform(get("/api/v1/proposals/" + id).header("X-Operator", "alice")).andExpect(jsonPath("$.stale").value(true));
    }

    private ResultActions publier(Chain c, long proposalId, Map<String, Object> corps) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + c.getId() + "/design").param("proposalId", String.valueOf(proposalId))
                .header("X-Operator", "bob").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)));
    }
}
