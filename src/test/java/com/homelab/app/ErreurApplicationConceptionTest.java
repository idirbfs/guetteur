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
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Erreur d'application dans la conception et l'API : champ propagerErreur, job ERREUR_APPLICATION validé et caché du catalogue. */
@SpringBootTest
@AutoConfigureMockMvc
class ErreurApplicationConceptionTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;

    @Test
    void propagerErreurTraverseLApiEtLaConception() throws Exception {
        Application app = application("EC-PROP");
        Chain chain = chaine(app, "c");
        Map<String, Object> champs = champs(app, "non-critique", "SHELL", "true");
        champs.put("propagerErreur", false);
        publier(chain, List.of(etape("a", "A", new LinkedHashMap<>(Map.of("fields", champs)))), List.of())
                .andExpect(status().isOk());
        Job cree = jobRepository.findByApplicationIdOrderByName(app.getId()).get(0);
        assertThat(cree.getPropagerErreur()).isFalse();
        mvc.perform(get("/api/v1/jobs/" + cree.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.propagerErreur").value(false));
        // absent de la requête : vrai par défaut à la création, inchangé à la modification
        Map<String, Object> sans = champs(app, "critique", "SHELL", "true");
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(sans)))
                .andExpect(status().is2xxSuccessful()).andExpect(jsonPath("$.propagerErreur").value(true));
    }

    @Test
    void publieUnJobErreurApplicationCacheDuCatalogue() throws Exception {
        Application app = application("EC-OK");
        Chain chain = chaine(app, "c");
        Map<String, Object> e = new LinkedHashMap<>(Map.of("fields",
                champs(app, "erreur-1", "ERREUR_APPLICATION", "{\"message\":\"Incident {{CHAINE}}\"}")));
        publier(chain, List.of(etape("e", "E", e)), List.of()).andExpect(status().isOk());
        assertThat(jobRepository.findByApplicationIdOrderByName(app.getId())).extracting(Job::getType)
                .contains(JobType.ERREUR_APPLICATION);
        mvc.perform(get("/api/v1/jobs").param("applicationId", String.valueOf(app.getId())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/v1/jobs").param("page", "0").param("applicationId", String.valueOf(app.getId())))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void refuseUnMessageAbsentVideOuTropLong() throws Exception {
        Application app = application("EC-MSG");
        Chain chain = chaine(app, "c");
        publier(chain, List.of(
                        etape("a", "A", Map.of("fields", champs(app, "e-a", "ERREUR_APPLICATION", "{}"))),
                        etape("b", "B", Map.of("fields", champs(app, "e-b", "ERREUR_APPLICATION", "{\"message\":\"  \"}"))),
                        etape("c", "C", Map.of("fields", champs(app, "e-c", "ERREUR_APPLICATION",
                                "{\"message\":\"" + "x".repeat(501) + "\"}"))),
                        etape("d", "D", Map.of("fields", champs(app, "e-d", "ERREUR_APPLICATION", "pas du json")))),
                List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems.length()").value(4))
                .andExpect(jsonPath("$.problems[?(@.ref=='a')].message").value(org.hamcrest.Matchers.hasItem(containsString("message"))))
                .andExpect(jsonPath("$.problems[?(@.ref=='c')].message").value(org.hamcrest.Matchers.hasItem(containsString("500"))));
    }

    @Test
    void refuseLaCreationDirecteDUnJobErreurInvalide() throws Exception {
        Application app = application("EC-JOB");
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(champs(app, "e", "ERREUR_APPLICATION", "{}"))))
                .andExpect(status().isBadRequest());
    }

    // ---- fabrique ----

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

    private static Map<String, Object> champs(Application app, String nom, String type, String payload) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("applicationId", app.getId());
        f.put("name", nom);
        f.put("type", type);
        f.put("taskPayload", payload);
        f.put("timeoutSeconds", 60);
        f.put("retryCount", 0);
        f.put("retryDelaySeconds", 0);
        return f;
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private Chain chaine(Application app, String nom) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(nom);
        return chainRepository.save(chain);
    }
}
