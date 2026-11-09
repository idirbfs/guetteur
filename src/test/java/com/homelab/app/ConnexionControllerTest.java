package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des connexions : CRUD, secrets absents des réponses et de l'audit, garde de suppression. */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionControllerTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String URL_JDBC = "{\"url\":\"jdbc:postgresql://h-secrete.local:5432/b\"}";

    @Autowired MockMvc mockMvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired JobRepository jobRepository;
    @Autowired AuditLogRepository auditRepository;

    private Application application() {
        Application app = new Application();
        app.setCode("CX" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App");
        return applicationRepository.save(app);
    }

    private String corps(Long appId, String nom, String type, String secretRef, String options) throws Exception {
        var n = MAPPER.createObjectNode();
        n.put("applicationId", appId);
        n.put("name", nom);
        n.put("type", type);
        n.put("username", "scheduler");
        if (secretRef != null) {
            n.put("secretRef", secretRef);
        }
        if (options != null) {
            n.put("options", options);
        }
        return MAPPER.writeValueAsString(n);
    }

    private long creer(Long appId, String nom) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(appId, nom, "JDBC", "db-prod/pwd", URL_JDBC)))
                .andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString()).get("id").asLong();
    }

    @Test
    void creeEtLitSansValeurDeSecret() throws Exception {
        Application app = application();
        long id = creer(app.getId(), "prod");

        MvcResult r = mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.secretRef").value("db-prod/pwd"))
                .andExpect(jsonPath("$.name").value("prod")).andReturn();
        JsonNode vue = MAPPER.readTree(r.getResponse().getContentAsString());
        assertThat(vue.fieldNames()).toIterable().doesNotContain("password", "secret", "motDePasse");

        mockMvc.perform(get("/api/v1/connexions?applicationId=" + app.getId()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void doubleMapping() throws Exception {
        long id = creer(application().getId(), "prod");
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/connexions/" + id)).andExpect(status().isOk());
    }

    @Test
    void nomDuplique409() throws Exception {
        Application app = application();
        creer(app.getId(), "prod");
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "prod", "JDBC", null, URL_JDBC)))
                .andExpect(status().isConflict());
    }

    @Test
    void nomInvalide400() throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(application().getId(), "nom invalide!", "JDBC", null, URL_JDBC)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void optionsJdbcSansUrl400() throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(application().getId(), "x", "JDBC", null, "{\"foo\":1}")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(application().getId(), "y", "JDBC", null, "pas du json")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void optionsSshSansEmpreinte400() throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(application().getId(), "x", "SSH", null, "{\"auth\":\"PASSWORD\"}")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void applicationNonModifiable400() throws Exception {
        Application a = application();
        long id = creer(a.getId(), "prod");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/connexions/" + id)
                        .contentType("application/json")
                        .content(corps(application().getId(), "prod", "JDBC", null, URL_JDBC)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void suppressionRefuseeSiUnJobLaReference409() throws Exception {
        Application app = application();
        long id = creer(app.getId(), "prod");
        Job job = new Job();
        job.setApplication(app);
        job.setName("requete-nocturne");
        job.setType(JobType.SQL_SCRIPT);
        job.setTaskPayload("{\"connexion\":\"prod\",\"sql\":\"SELECT 1\"}");
        jobRepository.save(job);
        Job autre = new Job(); // payload non JSON : ignoré, ne fait pas échouer la garde
        autre.setApplication(app);
        autre.setName("ssh-sans-json");
        autre.setType(JobType.SSH);
        autre.setTaskPayload("pas du json");
        jobRepository.save(autre);

        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("requete-nocturne")));

        jobRepository.delete(job);
        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void auditSansSecretNiOptions() throws Exception {
        long id = creer(application().getId(), "prod");
        List<AuditLog> entrees = auditRepository.findAll().stream()
                .filter(a -> ("connexion " + id).equals(a.getTarget())).toList();
        assertThat(entrees).hasSize(1);
        assertThat(entrees.get(0).getAction()).isEqualTo("CREATE_CONNEXION");
        assertThat(entrees.get(0).getDetails()).doesNotContain("db-prod/pwd").doesNotContain("h-secrete.local");
    }

    @Test
    void renommageRefuseSiUnJobLaReference409() throws Exception {
        Application app = application();
        long id = creer(app.getId(), "prod");
        Job job = new Job();
        job.setApplication(app);
        job.setName("requete");
        job.setType(JobType.SQL_SCRIPT);
        job.setTaskPayload("{\"connexion\":\"prod\",\"sql\":\"SELECT 1\"}");
        jobRepository.save(job);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/connexions/" + id)
                        .contentType("application/json")
                        .content(corps(app.getId(), "prod2", "JDBC", "db-prod/pwd", URL_JDBC)))
                .andExpect(status().isConflict());
    }
}
