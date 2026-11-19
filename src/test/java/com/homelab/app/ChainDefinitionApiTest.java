package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Parcours complet de l'API de définition (jalon 1) sur H2, via MockMvc. */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ChainDefinitionApiTest {

    @Autowired
    private MockMvc mockMvc;

    private static final ObjectMapper sharedMapper = new ObjectMapper();

    private static Long applicationId;
    private static Long jobAId;
    private static Long jobBId;
    private static Long chainId;
    private static Long stepAId;
    private static Long stepBId;
    private static Long calendarId;

    @Test
    @Order(1)
    void createApplication() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/applications")
                        .contentType("application/json")
                        .content("{\"code\":\"FIN\",\"name\":\"Finance\",\"description\":\"Batch comptable\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("FIN"))
                .andReturn();
        applicationId = extractId(result);
    }

    @Test
    @Order(2)
    void createJobs() throws Exception {
        chainId = extractId(mockMvc.perform(post("/api/v1/chains")
                        .contentType("application/json")
                        .content(json(Map.of("applicationId", applicationId, "name", "nuit-comptable"))))
                .andExpect(status().isOk())
                .andReturn());

        MvcResult a = mockMvc.perform(post("/api/v1/jobs")
                        .contentType("application/json")
                        .content(json(Map.of("chainId", chainId, "name", "import-comptes",
                                "type", "SHELL", "taskPayload", "echo import",
                                "timeoutSeconds", 600, "retryCount", 2, "retryDelaySeconds", 30))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("SHELL"))
                .andReturn();
        jobAId = extractId(a);

        MvcResult b = mockMvc.perform(post("/api/v1/jobs")
                        .contentType("application/json")
                        .content(json(Map.of("chainId", chainId, "name", "calcul-balances",
                                "type", "K8S_JOB", "taskPayload", "{\"args\":[\"/bin/sh\"]}"))))
                .andExpect(status().isOk())
                .andReturn();
        jobBId = extractId(b);

        // ko : application inconnue
        mockMvc.perform(post("/api/v1/jobs")
                        .contentType("application/json")
                        .content(json(Map.of("chainId", 99999, "name", "orphelin", "type", "HTTP"))))
                .andExpect(status().isNotFound());

        // ko : chainId obligatoire
        mockMvc.perform(post("/api/v1/jobs")
                        .contentType("application/json")
                        .content(json(Map.of("name", "sans-chaine", "type", "HTTP"))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @Order(3)
    void createChainWithStepsAndDependency() throws Exception {
        MvcResult s1 = mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps")
                        .contentType("application/json")
                        .content(json(Map.of("jobId", jobAId, "name", "etape-import", "orderHint", 1))))
                .andExpect(status().isOk())
                .andReturn();
        stepAId = extractId(s1);

        MvcResult s2 = mockMvc.perform(post("/api/v1/chains/" + chainId + "/steps")
                        .contentType("application/json")
                        .content(json(Map.of("jobId", jobBId, "name", "etape-balances", "orderHint", 2))))
                .andExpect(status().isOk())
                .andReturn();
        stepBId = extractId(s2);

        mockMvc.perform(post("/api/v1/chains/" + chainId + "/dependencies")
                        .contentType("application/json")
                        .content(json(Map.of("stepId", stepBId, "dependsOnStepId", stepAId, "condition", "ON_SUCCESS"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.condition").value("ON_SUCCESS"));

        // ko : auto-dépendance
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/dependencies")
                        .contentType("application/json")
                        .content(json(Map.of("stepId", stepAId, "dependsOnStepId", stepAId))))
                .andExpect(status().isBadRequest());

        // ko : étape d'une autre chaîne
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/dependencies")
                        .contentType("application/json")
                        .content(json(Map.of("stepId", stepBId, "dependsOnStepId", 99999))))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/api/v1/chains/" + chainId + "/steps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        mockMvc.perform(get("/api/v1/chains/" + chainId + "/dependencies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    @Order(4)
    void createCalendarWithDays() throws Exception {
        MvcResult env = mockMvc.perform(post("/api/v1/environments")
                        .contentType("application/json")
                        .content("{\"code\":\"CALENV\",\"description\":\"Calendriers\"}"))
                .andExpect(status().isOk())
                .andReturn();
        MvcResult c = mockMvc.perform(post("/api/v1/calendars")
                        .contentType("application/json")
                        .content(json(Map.of("environmentId", extractId(env), "name", "jours-ouvres", "kind", "STANDARD"))))
                .andExpect(status().isOk())
                .andReturn();
        calendarId = extractId(c);

        mockMvc.perform(put("/api/v1/calendars/" + calendarId + "/days?year=2026")
                        .contentType("application/json")
                        .content(json(List.of(
                                Map.of("dayDate", "2026-01-01", "status", "CLOSED", "label", "Jour de l'an"),
                                Map.of("dayDate", "2026-01-02", "status", "OPEN"),
                                Map.of("dayDate", "2026-01-03", "status", "CLOSED", "label", "Inventaire")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));

        mockMvc.perform(get("/api/v1/calendars/" + calendarId + "/days?year=2026"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
    }

    @Test
    @Order(5)
    void createTriggers() throws Exception {
        // CRON avec calendrier et J-1
        mockMvc.perform(post("/api/v1/triggers")
                        .contentType("application/json")
                        .content(json(Map.of("targetId", chainId, "scheduleType", "CRON",
                                "cronExpression", "0 0 2 * * *", "calendarId", calendarId,
                                "productionDateOffset", -1, "catchUpPolicy", "LATEST"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scheduleType").value("CRON"))
                .andExpect(jsonPath("$.productionDateOffset").value(-1));

        // ko : CRON sans expression
        mockMvc.perform(post("/api/v1/triggers")
                        .contentType("application/json")
                        .content(json(Map.of("targetId", chainId, "scheduleType", "CRON"))))
                .andExpect(status().isBadRequest());

        // ko : CYCLIC sans cycleSeconds
        mockMvc.perform(post("/api/v1/triggers")
                        .contentType("application/json")
                        .content(json(Map.of("targetId", chainId, "scheduleType", "CYCLIC"))))
                .andExpect(status().isBadRequest());

        // CYCLIC avec fenêtre
        mockMvc.perform(post("/api/v1/triggers")
                        .contentType("application/json")
                        .content(json(Map.of("targetId", chainId, "scheduleType", "CYCLIC", "cycleSeconds", 900,
                                "windowStartTime", "06:00:00", "windowEndTime", "20:00:00"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cycleSeconds").value(900));
    }

    @Test
    @Order(6)
    void monitoringEndpointsAreEmpty() throws Exception {
        mockMvc.perform(get("/api/v1/productions?date=2026-01-02"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    @Order(7)
    void cycleEstRefuse() throws Exception {
        // B dépend déjà de A : A dépendant de B fermerait un cycle
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/dependencies")
                        .contentType("application/json")
                        .content(json(Map.of("stepId", stepAId, "dependsOnStepId", stepBId))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("cycle")));
    }

    @Test
    @Order(8)
    void autoDependanceEstRefusee() throws Exception {
        mockMvc.perform(post("/api/v1/chains/" + chainId + "/dependencies")
                        .contentType("application/json")
                        .content(json(Map.of("stepId", stepAId, "dependsOnStepId", stepAId))))
                .andExpect(status().isBadRequest());
    }

    private static String json(Object o) {
        try {
            return sharedMapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Long extractId(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"id\"");
        return sharedMapper.readTree(body).get("id").asLong();
    }
}
