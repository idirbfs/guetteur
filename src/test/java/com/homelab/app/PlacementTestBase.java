package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** Jeu de données et appels communs aux tests du placement libre des boîtes (H2). */
@SpringBootTest
@AutoConfigureMockMvc
abstract class PlacementTestBase {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    // ---- Appels ----

    /** PUT /chains/{id}/design avec les étapes et liens donnés ; {@code extra} = sections ou champs en plus. */
    ResultActions publier(Chain chain, long version, List<Map<String, Object>> etapes,
                          List<Map<String, Object>> liens, Map<String, Object> extra) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        if (etapes != null) {
            corps.put("steps", etapes);
        }
        if (liens != null) {
            corps.put("dependencies", liens);
        }
        if (extra != null) {
            corps.putAll(extra);
        }
        return publierBrut(chain, json.writeValueAsString(corps));
    }

    ResultActions publier(Chain chain, long version, List<Map<String, Object>> etapes,
                          List<Map<String, Object>> liens) throws Exception {
        return publier(chain, version, etapes, liens, null);
    }

    ResultActions publierBrut(Chain chain, String corps) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(corps));
    }

    /** Étape existante renvoyée telle quelle (même nom, même job), avec une position si {@code x} n'est pas nul. */
    static Map<String, Object> etapeExistante(ChainStep step, Double x, Double y) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", "s" + step.getId());
        e.put("id", step.getId());
        e.put("name", step.getName());
        e.put("job", Map.of("id", step.getJob().getId()));
        if (x != null) {
            e.put("x", x);
        }
        if (y != null) {
            e.put("y", y);
        }
        return e;
    }

    static Map<String, Object> etapeNouvelle(String ref, String nom, Job job, Double x, Double y) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", ref);
        e.put("name", nom);
        e.put("job", Map.of("id", job.getId()));
        if (x != null) {
            e.put("x", x);
        }
        if (y != null) {
            e.put("y", y);
        }
        return e;
    }

    static Map<String, Object> lien(String from, String to, String condition) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("fromRef", from);
        l.put("toRef", to);
        l.put("condition", condition);
        return l;
    }

    // ---- Lectures ----

    JsonNode lire(String s) {
        try {
            return json.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> textes(JsonNode tableau) {
        List<String> textes = new ArrayList<>();
        tableau.forEach(n -> textes.add(n.asText()));
        return textes;
    }

    long version(Chain chain) {
        return chainRepository.findById(chain.getId()).orElseThrow().getVersion();
    }

    ChainStep relue(ChainStep step) {
        return stepRepository.findById(step.getId()).orElseThrow();
    }

    List<AuditLog> audits(Chain chain) {
        return auditLogRepository.findAll().stream()
                .filter(l -> ("chain " + chain.getId()).equals(l.getTarget()))
                .toList();
    }

    AuditLog auditUnique(Chain chain, String action) {
        List<AuditLog> logs = audits(chain);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getAction()).isEqualTo(action);
        return logs.get(0);
    }

    // ---- Jeu de données ----

    Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    Chain chaine(Application app, String nom) {
        return JobsDeTest.chaineNommee(chainRepository, app, nom);
    }

    /** Job créé directement dans la chaîne donnée. */
    Job jobDe(Chain chain, String nom) {
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobRepository.save(job);
    }

    Job job(Application app, String nom) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job.setTimeoutSeconds(60);
        return jobRepository.save(job);
    }

    ChainStep etape(Chain chain, Job job, String nom, Double x, Double y) {
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(nom);
        step.setPosX(x);
        step.setPosY(y);
        return stepRepository.save(step);
    }

    ChainDependency dependance(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
        ChainDependency dep = new ChainDependency();
        dep.setStep(step);
        dep.setDependsOnStep(prerequis);
        dep.setCondition(condition);
        return dependencyRepository.save(dep);
    }

    Production production(Chain chain, ProductionStatus statut) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(statut);
        return productionRepository.save(prod);
    }

    /** Un run sur chacune des étapes données dans la production. */
    void runs(Production prod, RunStatus statut, ChainStep... etapes) {
        for (ChainStep step : etapes) {
            Run run = new Run();
            run.setProduction(prod);
            run.setChainStep(step);
            run.setJob(step.getJob());
            run.setStatus(statut);
            run.setAttempt(1);
            runRepository.save(run);
        }
    }
}
