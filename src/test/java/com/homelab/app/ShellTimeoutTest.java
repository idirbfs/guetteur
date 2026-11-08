package com.homelab.app;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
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
 * Le timeout d'un job SHELL doit s'appliquer même quand le script ne produit aucune sortie
 * (cas du {@code sleep}) : le run passe en DONE_KO au lieu de rester RUNNING indéfiniment.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ShellTimeoutTest {

    @Autowired MockMvc mockMvc;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired RunScheduler runScheduler;

    @Test
    void jobSilencieuxQuiDepasseSonTimeoutPasseEnKo() throws Exception {
        Long appId = id(mockMvc.perform(post("/api/v1/applications").contentType("application/json")
                .content("{\"code\":\"TEST-TIMEOUT\",\"name\":\"Timeout\"}"))
                .andExpect(status().isOk()).andReturn());
        Long jobId = id(mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "sleep-long", "type", "SHELL",
                        "taskPayload", "sleep 30", "timeoutSeconds", 2, "retryCount", 0))))
                .andExpect(status().isOk()).andReturn());
        Long chainId = id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                .content(json(Map.of("applicationId", appId, "name", "chaine-timeout"))))
                .andExpect(status().isOk()).andReturn());
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps").contentType("application/json")
                .content(json(Map.of("jobId", jobId, "name", "etape-sleep", "orderHint", 1))))
                .andExpect(status().isOk());
        Long triggerId = id(mockMvc.perform(post("/api/v1/triggers").contentType("application/json")
                .content(json(Map.of("targetId", chainId, "scheduleType", "MANUAL", "productionDateOffset", -1))))
                .andExpect(status().isOk()).andReturn());

        Long productionId = id(mockMvc.perform(post("/api/v1/triggers/" + triggerId + "/fire"))
                .andExpect(status().isOk()).andReturn());

        // 2 s de timeout + marge : bien en dessous des 30 s du sleep
        Production prod = null;
        for (int i = 0; i < 30; i++) {
            runScheduler.advance();
            prod = productionRepository.findById(productionId).orElseThrow();
            if (prod.getStatus() == ProductionStatus.DONE_OK || prod.getStatus() == ProductionStatus.DONE_KO) {
                break;
            }
            Thread.sleep(500);
        }

        List<Run> runs = runRepository.findByProductionId(productionId);
        assertThat(prod.getStatus())
                .as("le timeout de 2 s doit terminer la production avant la fin du sleep de 30 s")
                .isEqualTo(ProductionStatus.DONE_KO);
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runs.get(0).getDetails()).contains("Timeout");
    }

    private static String json(Object o) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Long id(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"id\"");
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("id").asLong();
    }
}
