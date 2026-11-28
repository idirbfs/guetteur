package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainVersionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Conception d'étapes SUB_CHAIN : validation complète avant écriture (payload, cible, cycle, profondeur) avec des
 * problèmes {ref, field, message}, aussi pour les écrans hérités (jobs, étapes). Double mapping des routes inchangé.
 */
class SubChainDesignTest extends SubChainTestBase {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ChainVersionRepository versionRepository;

    // ---- Publication valide ----

    @Test
    void publieUneEtapeSousChaineAvecUnNouveauJob() throws Exception {
        Environment app = app("SCD-OK");
        Chain cible = chain(app, "cible");
        shell(cible, "c1", "true");
        Chain a = chain(app, "parent");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "lancer", app, payload(cible))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));

        ChainStep step = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(a.getId()).get(0);
        assertThat(step.getJob().getType()).isEqualTo(JobType.SUB_CHAIN);
        assertThat(step.getJob().getTaskPayload()).isEqualTo(payload(cible));
    }

    @Test
    void lAncienPrefixDeRouteFonctionneAussi() throws Exception {
        Environment app = app("SCD-ROUTE");
        Chain cible = chain(app, "cible");
        shell(cible, "c1", "true");
        Chain a = chain(app, "parent");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "lancer", app, payload(cible))))
                .andExpect(status().isOk());
    }

    @Test
    void instantaneEtAuditNExposentPasLePayload() throws Exception {
        Environment app = app("SCD-SNAP");
        Chain cible = chain(app, "cible");
        shell(cible, "c1", "true");
        Chain a = chain(app, "parent");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "lancer", app, payload(cible)))).andExpect(status().isOk());

        String snapshot = versionRepository.findAll().stream()
                .filter(v -> v.getChainId().equals(a.getId())).findFirst().orElseThrow().getSnapshot();
        assertThat(snapshot).contains("SUB_CHAIN");
        assertThat(auditRepository.findAll()).filteredOn(l -> "PUBLISH_CHAIN_DESIGN".equals(l.getAction())
                        && ("chain " + a.getId()).equals(l.getTarget()))
                .isNotEmpty()
                .allSatisfy(l -> assertThat(l.getDetails()).doesNotContain("chainId"));
    }

    // ---- Payload et cible ----

    @Test
    void payloadInvalideDonneUnProblemeSurLEtapeEtNEcritRien() throws Exception {
        Environment app = app("SCD-INV");
        Chain a = chain(app, "parent");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "lancer", app, "{\"dateMode\": \"SAME\"}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s"))
                .andExpect(jsonPath("$.problems[0].field").value("job.taskPayload"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("dateMode")));

        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(a.getId())).isEmpty();
        assertThat(chainRepository.findById(a.getId()).orElseThrow().getVersion()).isZero();
    }

    @Test
    void cibleInconnueEstRefusee() throws Exception {
        Environment app = app("SCD-INC");
        Chain a = chain(app, "parent");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "lancer", app, "{\"chainId\": 987654321}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("introuvable")));
    }

    @Test
    void cibleParNomAmbigueEstRefusee() throws Exception {
        Environment app = app("SCD-AMB");
        chain(app, "double");
        chain(app, "double");
        Chain a = chain(app, "parent");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "lancer", app, "{\"chain\": \"double\"}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("chainId")));
    }

    // ---- Cycles ----

    @Test
    void chaineQuiSeCibleElleMemeEstRefusee() throws Exception {
        Environment app = app("SCD-AUTO");
        Chain a = chain(app, "a");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "boucle", app, payload(a))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("Cycle")));
    }

    @Test
    void cycleDirectABAEstRefuse() throws Exception {
        Environment app = app("SCD-AB");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        sub(b, "vers-a", a); // B -> A déjà en base

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "vers-b", app, payload(b))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s"))
                .andExpect(jsonPath("$.problems[0].field").value("job.taskPayload"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("« a » -> « b » -> « a »")));
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(a.getId())).isEmpty();
    }

    @Test
    void cycleIndirectABCAEstRefuse() throws Exception {
        Environment app = app("SCD-ABC");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        Chain c = chain(app, "c");
        sub(b, "vers-c", c);
        sub(c, "vers-a", a);

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "vers-b", app, payload(b))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message").value(
                        org.hamcrest.Matchers.containsString("« a » -> « b » -> « c » -> « a »")));
    }

    @Test
    void cycleViaUneCibleParNomEntreApplicationsEstRefuse() throws Exception {
        Environment app1 = app("SCD-NOM1");
        Environment app2 = app("SCD-NOM2");
        Chain a = chain(app1, "a");
        Chain b = chain(app2, "b");
        sub(b, "vers-a", "{\"chain\": \"a\", \"application\": \"SCD-NOM1\"}");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "vers-b", app1,
                "{\"chain\": \"b\", \"application\": \"SCD-NOM2\"}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("Cycle")));
    }

    @Test
    void champApplicationSansEnvironnementCorrespondantEstRefuse() throws Exception {
        Environment app1 = app("SCD-INCONNU");
        Chain a = chain(app1, "a");
        chain(app1, "b");

        publier("/api/v1", a, 0, List.of(etapeSousChaine("s", "vers-b", app1,
                "{\"chain\": \"b\", \"application\": \"N-EXISTE-PAS\"}")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("introuvable")));
    }

    @Test
    void publierUnJobQuiFermeraitUnCycleEstRefuse() throws Exception {
        Environment app = app("SCD-PART");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        sub(a, "vers-b", b);                       // A -> B
        ChainStep chezB = shell(b, "partage", "echo");
        Job job = chezB.getJob();

        // B publie : son job devient une sous-chaîne vers A : A -> B -> A
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("name", job.getName());
        champs.put("type", "SUB_CHAIN");
        champs.put("taskPayload", payload(a));
        Map<String, Object> jobModifie = new LinkedHashMap<>();
        jobModifie.put("id", job.getId());
        jobModifie.put("fields", champs);
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", "p");
        etape.put("id", chezB.getId());
        etape.put("name", "partage");
        etape.put("job", jobModifie);

        publier("/api/v1", b, 0, List.of(etape))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("p"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("Cycle")));
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getType()).isEqualTo(JobType.SHELL);
    }

    // ---- Profondeur ----

    @Test
    void profondeurAuDelaDuMaximumEstRefusee() throws Exception {
        Environment app = app("SCD-PROF");
        // c1 -> c2 -> c3 -> c4 -> c5 -> c6 : 5 arcs ; c0 -> c1 en ferait 6 (maximum 5)
        Chain tete = chain(app, "c6");
        for (int i = 5; i >= 1; i--) {
            Chain c = chain(app, "c" + i);
            sub(c, "vers-c" + (i + 1), tete);
            tete = c;
        }
        Chain c0 = chain(app, "c0");

        publier("/api/v1", c0, 0, List.of(etapeSousChaine("s", "vers-c1", app, payload(tete))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString("rofondeur")));
    }

    @Test
    void profondeurAuMaximumEstAcceptee() throws Exception {
        Environment app = app("SCD-PMAX");
        // c1 -> ... -> c5 : 4 arcs ; c0 -> c1 en fait 5 = le maximum
        Chain tete = chain(app, "c5");
        for (int i = 4; i >= 1; i--) {
            Chain c = chain(app, "c" + i);
            sub(c, "vers-c" + (i + 1), tete);
            tete = c;
        }
        Chain c0 = chain(app, "c0");

        publier("/api/v1", c0, 0, List.of(etapeSousChaine("s", "vers-c1", app, payload(tete))))
                .andExpect(status().isOk());
    }

    // ---- Écrans hérités ----

    @Test
    void creerUnJobSubChainInvalideEstRefuse() throws Exception {
        Environment app = app("SCD-JOB");
        Chain hote = chain(app, "hote");

        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("chainId", hote.getId(), "name", "sc",
                                "type", "SUB_CHAIN", "taskPayload", "{}"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("chainId")));
        assertThat(JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId())).isEmpty();
    }

    @Test
    void creerUnJobSubChainValideFonctionne() throws Exception {
        Environment app = app("SCD-JOB2");
        Chain cible = chain(app, "cible");
        Chain hote = chain(app, "hote");

        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("chainId", hote.getId(), "name", "sc",
                                "type", "SUB_CHAIN", "taskPayload", payload(cible)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("SUB_CHAIN"));
    }

    @Test
    void modifierUnJobQuiFermeraitUnCycleEstRefuse() throws Exception {
        Environment app = app("SCD-JOBUP");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        sub(a, "vers-b", b);
        ChainStep chezB = shell(b, "x", "echo");

        mvc.perform(put("/api/v1/jobs/" + chezB.getJob().getId()).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("environmentId", app.getId(), "name", "x",
                                "type", "SUB_CHAIN", "taskPayload", payload(a)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Cycle")));
        assertThat(jobRepository.findById(chezB.getJob().getId()).orElseThrow().getType()).isEqualTo(JobType.SHELL);
    }

    @Test
    void ajouterUneEtapeQuiFermeraitUnCycleEstRefuse() throws Exception {
        Environment app = app("SCD-STEP");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        sub(b, "vers-a", a);
        Job jobVersB = jobRepository.save(jobSubChain(app, "vers-b", payload(b)));

        mvc.perform(post("/api/v1/chains/" + a.getId() + "/steps").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("jobId", jobVersB.getId(), "name", "vers-b"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Cycle")));
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(a.getId())).isEmpty();
    }

    @Test
    void ajouterUneEtapeSousChaineValideFonctionne() throws Exception {
        Environment app = app("SCD-STEP2");
        Chain a = chain(app, "a");
        Chain b = chain(app, "b");
        Job jobVersB = jobRepository.save(jobSubChain(app, "vers-b", payload(b)));

        mvc.perform(post("/api/v1/chains/" + a.getId() + "/steps").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("jobId", jobVersB.getId(), "name", "vers-b"))))
                .andExpect(status().isOk());
    }

    // ---- Outils ----

    private Job jobSubChain(Environment app, String nom, String payload) {
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        j.setName(nom);
        j.setType(JobType.SUB_CHAIN);
        j.setTaskPayload(payload);
        return j;
    }

    private ChainStep nouvelleEtape(Chain chain, Job job, String nom) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        return s;
    }

    private Map<String, Object> etapeSousChaine(String ref, String nom, Environment app, String payload) {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("name", "job-" + nom);
        champs.put("type", "SUB_CHAIN");
        champs.put("taskPayload", payload);
        Map<String, Object> etape = new LinkedHashMap<>();
        etape.put("ref", ref);
        etape.put("name", nom);
        etape.put("job", Map.of("fields", champs));
        return etape;
    }

    private ResultActions publier(String prefixe, Chain chain, long version, List<Map<String, Object>> etapes)
            throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("steps", etapes);
        corps.put("dependencies", List.of());
        return mvc.perform(put(prefixe + "/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }
}
