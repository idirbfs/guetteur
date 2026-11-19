package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobRessourceRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des ressources : CRUD, unicité par environnement, garde-fous de suppression, audit, double mapping. */
@SpringBootTest
@AutoConfigureMockMvc
class RessourceApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired JobRepository jobRepository;
    @Autowired com.homelab.app.repository.ChainRepository chains;
    @Autowired JobRessourceRepository jobRessourceRepository;
    @Autowired AuditLogRepository auditLogRepository;

    private Environment env() {
        return environmentRepository.save(new Environment("RES-ENV-" + SEQ.incrementAndGet()));
    }

    private ResultActions creer(String prefixe, Environment env, String nom, String type, Integer capacite, Integer ttl) throws Exception {
        String corps = "{\"environmentId\":" + env.getId() + ",\"name\":\"" + nom + "\",\"type\":\"" + type + "\""
                + (capacite == null ? "" : ",\"capacite\":" + capacite) + (ttl == null ? "" : ",\"ttlSecondes\":" + ttl) + "}";
        return mvc.perform(post(prefixe + "/ressources").header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON).content(corps));
    }

    private long id(ResultActions r) throws Exception {
        return json.readTree(r.andReturn().getResponse().getContentAsString()).get("id").asLong();
    }

    @Test
    void creationLectureModificationEtSuppressionAvecLesDeuxPrefixes() throws Exception {
        Environment env = env();
        ResultActions c = creer("/api/v1", env, "licence-sas", "QUOTA", 4, 120)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("QUOTA"))
                .andExpect(jsonPath("$.capacite").value(4))
                .andExpect(jsonPath("$.ttlSecondes").value(120))
                .andExpect(jsonPath("$.utilise").value(0));
        long id = id(c);

        mvc.perform(get("/api/ressources").param("environmentId", env.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].name").value("licence-sas"))
                .andExpect(jsonPath("$[0].enAttente").value(0));
        mvc.perform(get("/api/v1/ressources/" + id)).andExpect(status().isOk());

        mvc.perform(put("/api/ressources/" + id).header("X-Operator", "alice").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + env.getId() + ",\"name\":\"licence-sas2\",\"type\":\"QUOTA\",\"capacite\":6}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.capacite").value(6))
                .andExpect(jsonPath("$.ttlSecondes").value(3600));

        mvc.perform(delete("/api/v1/ressources/" + id).header("X-Operator", "alice")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/ressources/" + id)).andExpect(status().isNotFound());

        assertThat(auditLogRepository.findAll().stream().filter(l -> ("ressource " + id).equals(l.getTarget()))
                .map(AuditLog::getAction)).containsExactlyInAnyOrder("CREATE_RESSOURCE", "UPDATE_RESSOURCE", "DELETE_RESSOURCE");
    }

    @Test
    void unMutexAUneCapaciteDeUnEtUnQuotaUneCapacitePositive() throws Exception {
        Environment env = env();
        creer("/api/v1", env, "m1", "MUTEX", null, null).andExpect(status().isOk()).andExpect(jsonPath("$.capacite").value(1));
        creer("/api/v1", env, "m2", "MUTEX", 3, null).andExpect(status().isBadRequest());
        creer("/api/v1", env, "q0", "QUOTA", 0, null).andExpect(status().isBadRequest());
        creer("/api/v1", env, "q?", "QUOTA", null, null).andExpect(status().isBadRequest());
        creer("/api/v1", env, "q1", "QUOTA", 2, 0).andExpect(status().isBadRequest());
    }

    @Test
    void lNomEstUniqueParEnvironnementSansTenirCompteDeLaCasse() throws Exception {
        Environment env = env();
        creer("/api/v1", env, "Base-Prod", "MUTEX", null, null).andExpect(status().isOk());
        creer("/api/v1", env, "base-prod", "MUTEX", null, null).andExpect(status().isConflict());
        creer("/api/v1", env(), "Base-Prod", "MUTEX", null, null).andExpect(status().isOk());
    }

    @Test
    void uneRessourceUtiliseeParUnJobNePeutPasEtreSupprimeeNiRetrecie() throws Exception {
        Environment env = env();
        long id = id(creer("/api/v1", env, "pool", "QUOTA", 5, null));
        Application app = new Application();
        app.setCode("RA-" + SEQ.incrementAndGet());
        app.setName(app.getCode());
        app = applicationRepository.save(app);
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chains, app));
        j.setName("gros-job");
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j = jobRepository.save(j);
        jobRessourceRepository.save(new JobRessource(j.getId(), id, 4));

        mvc.perform(delete("/api/v1/ressources/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("gros-job")));
        mvc.perform(put("/api/v1/ressources/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + env.getId() + ",\"name\":\"pool\",\"type\":\"QUOTA\",\"capacite\":3}"))
                .andExpect(status().isConflict());

        mvc.perform(get("/api/v1/ressources/par-jobs").param("ids", j.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$['" + j.getId() + "'][0].name").value("pool"))
                .andExpect(jsonPath("$['" + j.getId() + "'][0].quantite").value(4));
    }

    @Test
    void lEnvironnementEstObligatoireEtNonModifiable() throws Exception {
        Environment env = env();
        long id = id(creer("/api/v1", env, "x", "MUTEX", null, null));
        mvc.perform(put("/api/v1/ressources/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"environmentId\":" + env().getId() + ",\"name\":\"x\",\"type\":\"MUTEX\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/ressources").param("environmentId", "999999")).andExpect(status().isNotFound());
    }
}
