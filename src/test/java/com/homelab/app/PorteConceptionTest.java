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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Portes logiques dans la conception : validation (opérateur, nombre d'entrées) et catalogue de jobs. */
@SpringBootTest
@AutoConfigureMockMvc
class PorteConceptionTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;

    @Test
    void publieUnePorteOuEtLaCacheDuCatalogue() throws Exception {
        Application app = application("PC-OK");
        Job job = job(app, "j");
        Chain chain = chaine(app, "c");
        publier(chain, List.of(etape("a", "A", Map.of("id", job.getId())), etape("b", "B", Map.of("id", job.getId())),
                        etape("p", "Porte", porte(app, "porte-1", "{\"operateur\":\"OU\"}"))),
                List.of(lien("a", "p"), lien("b", "p")))
                .andExpect(status().isOk());
        assertThat(jobRepository.findByApplicationIdOrderByName(app.getId())).extracting(Job::getType).contains(JobType.GATE);
        mvc.perform(get("/api/v1/jobs").param("applicationId", String.valueOf(app.getId())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/v1/jobs").param("page", "0").param("applicationId", String.valueOf(app.getId())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    }

    @Test
    void refuseUnePorteEtAvecUneSeuleEntree() throws Exception {
        Application app = application("PC-ARITE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "c");
        publier(chain, List.of(etape("a", "A", Map.of("id", job.getId())),
                        etape("p", "Porte", porte(app, "porte-2", "{\"operateur\":\"ET\"}"))),
                List.of(lien("a", "p")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("p"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("au moins deux")));
    }

    @Test
    void refuseUnePorteNonAvecDeuxEntreesEtUnOperateurInconnu() throws Exception {
        Application app = application("PC-NON");
        Job job = job(app, "j");
        Chain chain = chaine(app, "c");
        publier(chain, List.of(etape("a", "A", Map.of("id", job.getId())), etape("b", "B", Map.of("id", job.getId())),
                        etape("p", "Porte", porte(app, "porte-3", "{\"operateur\":\"NON\"}")),
                        etape("q", "Autre", porte(app, "porte-4", "{\"operateur\":\"NAND\"}"))),
                List.of(lien("a", "p"), lien("b", "p"), lien("a", "q"), lien("b", "q")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[?(@.ref=='p')].message").value(org.hamcrest.Matchers.hasItem(org.hamcrest.Matchers.containsString("exactement un"))))
                .andExpect(jsonPath("$.problems[?(@.ref=='q')].message").value(org.hamcrest.Matchers.hasItem(org.hamcrest.Matchers.containsString("inconnu"))));
    }

    @Test
    void refuseLaCreationDirecteDUnJobPorteInvalide() throws Exception {
        Application app = application("PC-JOB");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(porte(app, "porte-5", "n'importe quoi").get("fields"))))
                .andExpect(status().isBadRequest());
    }

    private ResultActions publier(Chain chain, List<Map<String, Object>> etapes, List<Map<String, Object>> liens) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 0);
        corps.put("steps", etapes);
        corps.put("dependencies", liens);
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)));
    }

    private static Map<String, Object> etape(String ref, String nom, Map<String, Object> job) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", ref);
        e.put("name", nom);
        e.put("job", job);
        return e;
    }

    private static Map<String, Object> porte(Application app, String nom, String payload) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("applicationId", app.getId());
        f.put("name", nom);
        f.put("type", "GATE");
        f.put("taskPayload", payload);
        f.put("timeoutSeconds", 60);
        f.put("retryCount", 0);
        f.put("retryDelaySeconds", 0);
        return new LinkedHashMap<>(Map.of("fields", f));
    }

    private static Map<String, Object> lien(String from, String to) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("fromRef", from);
        l.put("toRef", to);
        l.put("condition", "ON_SUCCESS");
        return l;
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private Job job(Application app, String nom) {
        Job job = new Job();
        job.setApplication(app);
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobRepository.save(job);
    }

    private Chain chaine(Application app, String nom) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(nom);
        return chainRepository.save(chain);
    }
}
