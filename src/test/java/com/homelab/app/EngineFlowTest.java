package com.homelab.app;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Bout en bout du moteur (jalon 2) : déclencheur manuel -> production ->
 * enchaînement DAG -> statuts, retries et propagation d'échec.
 * L'exécution SHELL est réelle (/bin/sh -c).
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class EngineFlowTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProductionRepository productionRepository;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private RunScheduler runScheduler;

    private static Long koJobId;
    private static Long okJobId;
    private static Long chainId;
    private static Long step1Id;
    private static Long step2Id;
    private static Long triggerId;

    @Test
    @Order(1)
    void setupDefinitions() throws Exception {
        Long appId = extractId(mockMvc.perform(post("/api/v1/applications")
                        .contentType("application/json")
                        .content("{\"code\":\"TEST-ENGINE\",\"name\":\"Moteur\"}"))
                .andExpect(status().isOk()).andReturn());

        koJobId = extractId(mockMvc.perform(post("/api/v1/jobs")
                        .contentType("application/json")
                        .content(json(Map.of("applicationId", appId, "name", "echo-ko",
                                "type", "SHELL", "taskPayload", "echo plante; exit 1",
                                "retryCount", 1, "retryDelaySeconds", 1))))
                .andExpect(status().isOk()).andReturn());

        okJobId = extractId(mockMvc.perform(post("/api/v1/jobs")
                        .contentType("application/json")
                        .content(json(Map.of("applicationId", appId, "name", "echo-ok",
                                "type", "SHELL", "taskPayload", "echo tout-va-bien"))))
                .andExpect(status().isOk()).andReturn());

        chainId = extractId(mockMvc.perform(post("/api/v1/chains")
                        .contentType("application/json")
                        .content(json(Map.of("applicationId", appId, "name", "chaine-moteur"))))
                .andExpect(status().isOk()).andReturn());

        step1Id = extractId(mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps")
                        .contentType("application/json")
                        .content(json(Map.of("jobId", koJobId, "name", "etape-1", "orderHint", 1))))
                .andExpect(status().isOk()).andReturn());

        step2Id = extractId(mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps")
                        .contentType("application/json")
                        .content(json(Map.of("jobId", okJobId, "name", "etape-2", "orderHint", 2))))
                .andExpect(status().isOk()).andReturn());

        // etape-2 ne s'exécute que si etape-1 est OK
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/dependencies")
                        .contentType("application/json")
                        .content(json(Map.of("stepId", step2Id, "dependsOnStepId", step1Id, "condition", "ON_SUCCESS"))))
                .andExpect(status().isOk());

        // Déclencheur manuel (le test pilote le moteur lui-même)
        triggerId = extractId(mockMvc.perform(post("/api/v1/triggers")
                        .contentType("application/json")
                        .content(json(Map.of("targetId", chainId, "scheduleType", "MANUAL",
                                "productionDateOffset", -1))))
                .andExpect(status().isOk()).andReturn());
    }

    @Test
    @Order(2)
    void runFullCycle() throws Exception {
        MvcResult fire = mockMvc.perform(post("/api/v1/triggers/" + triggerId + "/fire"))
                .andExpect(status().isOk())
                .andReturn();
        Long productionId = extractId(fire);

        Production prod = awaitTerminal(productionId);
        assertThat(prod.getStatus()).isEqualTo(ProductionStatus.DONE_KO);

        List<Run> runs = runRepository.findByProductionId(productionId);
        Run step1 = runs.stream().filter(r -> r.getChainStep().getId().equals(step1Id)).findFirst().orElseThrow();
        Run step2 = runs.stream().filter(r -> r.getChainStep().getId().equals(step2Id)).findFirst().orElseThrow();

        // La step KO doit être en échec après 2 tentatives (1 exécution + 1 retry)
        assertThat(step1.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(step1.getAttempt()).isEqualTo(2);
        // La step 2 (ON_SUCCESS après échec) doit avoir été sautée
        assertThat(step2.getStatus()).isEqualTo(RunStatus.SKIPPED);
    }

    private Production awaitTerminal(Long productionId) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            runScheduler.advance();
            Production prod = productionRepository.findById(productionId).orElseThrow();
            if (prod.getStatus() == ProductionStatus.DONE_OK || prod.getStatus() == ProductionStatus.DONE_KO) {
                return prod;
            }
            Thread.sleep(500);
        }
        return productionRepository.findById(productionId).orElseThrow();
    }

    private static String json(Object o) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Long extractId(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"id\"");
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("id").asLong();
    }
}
