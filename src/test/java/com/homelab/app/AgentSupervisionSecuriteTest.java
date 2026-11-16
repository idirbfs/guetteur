package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Authentification du superviseur par le jeton de l'agent (Bearer, empreinte) : tout échec = 401 sans corps. */
@SpringBootTest
@AutoConfigureMockMvc
class AgentSupervisionSecuriteTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String[] ROUTES = {"/api/v1/agents/supervision/ordre", "/api/agents/supervision/ordre"};

    @Autowired MockMvc mvc;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;

    private AgentService.AgentCree creer() {
        return agentService.creer("sec-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test");
    }

    @Test
    void sansJeton401() throws Exception {
        for (String route : ROUTES) {
            mvc.perform(get(route)).andExpect(status().isUnauthorized())
                    .andExpect(header().string("WWW-Authenticate", "Bearer")).andExpect(content().string(""));
            mvc.perform(get(route).header("Authorization", "Basic abc")).andExpect(status().isUnauthorized());
            mvc.perform(get(route).header("Authorization", "Bearer ")).andExpect(status().isUnauthorized());
            mvc.perform(get(route).header("Authorization", "Bearer inconnu")).andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/v1/agents/supervision/rapport").contentType("application/json")
                .content("{\"ordreId\":0,\"etape\":\"ECHEC\"}")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/agents/supervision/paquets/1.0.0")).andExpect(status().isUnauthorized());
    }

    @Test
    void cheminEncodeContourneLeFiltre401() throws Exception {
        mvc.perform(get(java.net.URI.create("/api/v1/agents/%73upervision/ordre"))).andExpect(status().isUnauthorized())
                .andExpect(content().string(""));
        mvc.perform(get(java.net.URI.create("/api/v1/agents/%73upervision/ordre")).header("Authorization", "Bearer inconnu"))
                .andExpect(status().isUnauthorized()).andExpect(content().string(""));
    }

    @Test
    void jetonRegenere401SansCorps() throws Exception {
        AgentService.AgentCree c = creer();
        mvc.perform(get(ROUTES[0]).header("Authorization", "Bearer " + c.jeton())).andExpect(status().isOk());
        agentService.regenererJeton(c.agent().getId(), "test");
        mvc.perform(get(ROUTES[0]).header("Authorization", "Bearer " + c.jeton()))
                .andExpect(status().isUnauthorized()).andExpect(content().string(""))
                .andExpect(header().string("WWW-Authenticate", "Bearer"));
    }

    @Test
    void agentSupprime401() throws Exception {
        AgentService.AgentCree c = creer();
        agents.deleteById(c.agent().getId());
        mvc.perform(get(ROUTES[1]).header("Authorization", "Bearer " + c.jeton()))
                .andExpect(status().isUnauthorized()).andExpect(content().string(""));
    }

    @Test
    void unAgentNeLitPasLOrdreDUnAutre() throws Exception {
        AgentService.AgentCree a = creer();
        AgentService.AgentCree b = creer();
        Agent ligneB = agents.findById(b.agent().getId()).orElseThrow();
        ligneB.setMajOrdreId(42);
        agents.saveAndFlush(ligneB);
        // l'identifiant fourni en paramètre est ignoré : seul le jeton compte
        mvc.perform(get(ROUTES[0]).param("agentId", String.valueOf(b.agent().getId()))
                        .header("Authorization", "Bearer " + a.jeton()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ordreId").value(0));
        mvc.perform(get(ROUTES[0]).header("Authorization", "Bearer " + b.jeton()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.ordreId").value(42));
        assertThat(agents.findById(a.agent().getId()).orElseThrow().getSuperviseurDernierContact()).isNotNull();
    }
}
