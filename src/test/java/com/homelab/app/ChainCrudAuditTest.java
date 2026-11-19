package com.homelab.app;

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
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Les écrans chaînes / étapes / liens tracent l'auteur et incrémentent la version de la chaîne. */
@SpringBootTest
@AutoConfigureMockMvc
class ChainCrudAuditTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    @Test
    void creerUneEtapeTraceEtIncrementeLaVersion() throws Exception {
        Fixture f = fixture("CA-CREATE");
        long avant = version(f.chain);

        mvc.perform(post("/api/v1/chains/" + f.chain.getId() + "/steps")
                        .header("X-Operator", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + f.job.getId() + ",\"name\":\"Extraire\"}"))
                .andExpect(status().isOk());

        assertThat(version(f.chain)).isEqualTo(avant + 1);
        AuditLog log = unique(f.chain, "CREATE_STEP");
        assertThat(log.getWho()).isEqualTo("alice");
        assertThat(log.getDetails()).isEqualTo("étape « Extraire » ajoutée (job " + f.job.getId() + ")");
    }

    @Test
    void sansEnTeteLAuteurEstConsole() throws Exception {
        Fixture f = fixture("CA-CONSOLE");

        mvc.perform(post("/api/chains/" + f.chain.getId() + "/steps")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + f.job.getId() + ",\"name\":\"Charger\"}"))
                .andExpect(status().isOk());

        assertThat(unique(f.chain, "CREATE_STEP").getWho()).isEqualTo("console");
    }

    @Test
    void supprimerUneDependanceIncrementeLaVersion() throws Exception {
        Fixture f = fixture("CA-DELDEP");
        ChainDependency dep = dependance(f.b, f.a, DependencyCondition.ON_FAILURE);
        long avant = version(f.chain);

        mvc.perform(delete("/api/v1/chains/" + f.chain.getId() + "/dependencies/" + dep.getId())
                        .header("X-Operator", "bob"))
                .andExpect(status().is2xxSuccessful());

        assertThat(version(f.chain)).isEqualTo(avant + 1);
        AuditLog log = unique(f.chain, "DELETE_DEPENDENCY");
        assertThat(log.getWho()).isEqualTo("bob");
        assertThat(log.getDetails()).isEqualTo("dépendance « B » après « A » (ON_FAILURE) supprimée");
    }

    @Test
    void lesAutresActionsSontTracees() throws Exception {
        Fixture f = fixture("CA-AUTRES");
        String base = "/api/v1/chains/" + f.chain.getId();
        long avant = version(f.chain);

        // dépendance créée puis étape modifiée puis étape supprimée : 3 bumps
        mvc.perform(post(base + "/dependencies").header("X-Operator", "carol")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepId\":" + f.b.getId() + ",\"dependsOnStepId\":" + f.a.getId() + "}"))
                .andExpect(status().is2xxSuccessful());
        mvc.perform(put(base + "/steps/" + f.b.getId()).header("X-Operator", "carol")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + f.job.getId() + ",\"name\":\"B2\"}"))
                .andExpect(status().is2xxSuccessful());
        mvc.perform(delete(base + "/steps/" + f.b.getId()).header("X-Operator", "carol"))
                .andExpect(status().is2xxSuccessful());

        assertThat(version(f.chain)).isEqualTo(avant + 3);
        assertThat(unique(f.chain, "CREATE_DEPENDENCY").getWho()).isEqualTo("carol");
        assertThat(unique(f.chain, "UPDATE_STEP").getDetails()).contains("B2");
        assertThat(unique(f.chain, "DELETE_STEP").getDetails()).contains("B2");

        // chaîne : création, modification, suppression (pas de bump, audit seul)
        String corps = "{\"applicationId\":" + f.chain.getApplication().getId() + ",\"name\":\"nouvelle\"}";
        String reponse = mvc.perform(post("/api/v1/chains").header("X-Operator", "dave")
                        .contentType(MediaType.APPLICATION_JSON).content(corps))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsString();
        long id = Long.parseLong(reponse.replaceAll("^.*?\"id\":(\\d+).*", "$1"));
        mvc.perform(put("/api/v1/chains/" + id).header("X-Operator", "dave")
                        .contentType(MediaType.APPLICATION_JSON).content(corps.replace("nouvelle", "renommee")))
                .andExpect(status().is2xxSuccessful());
        mvc.perform(delete("/api/v1/chains/" + id).header("X-Operator", "dave"))
                .andExpect(status().is2xxSuccessful());
        for (String action : List.of("CREATE_CHAIN", "UPDATE_CHAIN", "DELETE_CHAIN")) {
            List<AuditLog> logs = auditLogRepository.findAll().stream()
                    .filter(l -> l.getAction().equals(action) && l.getTarget().equals("chain " + id))
                    .toList();
            assertThat(logs).as(action).hasSize(1);
            assertThat(logs.get(0).getWho()).isEqualTo("dave");
        }
    }

    @Test
    void supprimerUneEtapeAvecHistoriqueLaRetire() throws Exception {
        Fixture f = fixture("CA-RETRAIT");
        ChainDependency lien = dependance(f.b, f.a, DependencyCondition.ON_SUCCESS);
        historique(f.chain, f.b);
        long avant = version(f.chain);

        mvc.perform(delete("/api/v1/chains/" + f.chain.getId() + "/steps/" + f.b.getId()).header("X-Operator", "erin"))
                .andExpect(status().isOk());

        ChainStep b = stepRepository.findById(f.b.getId()).orElseThrow();
        assertThat(b.isRetired()).as("une étape qui a des runs est retirée, pas supprimée").isTrue();
        assertThat(dependencyRepository.findById(lien.getId())).as("ses liens sont conservés").isPresent();
        assertThat(version(f.chain)).isEqualTo(avant + 1);
        AuditLog log = unique(f.chain, "DELETE_STEP");
        assertThat(log.getWho()).isEqualTo("erin");
        assertThat(log.getDetails()).contains("« B »").contains("retirée");
    }

    @Test
    void modifierUneEtapeRetireeEstRefuse() throws Exception {
        Fixture f = fixture("CA-RETIREE");
        ChainStep b = f.b;
        b.setRetired(true);
        b = stepRepository.save(b);
        long avant = version(f.chain);

        mvc.perform(put("/api/v1/chains/" + f.chain.getId() + "/steps/" + b.getId())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jobId\":" + f.job.getId() + ",\"name\":\"B2\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(containsString("retirée")));

        assertThat(stepRepository.findById(b.getId()).orElseThrow().getName()).isEqualTo("B");
        assertThat(version(f.chain)).isEqualTo(avant);
    }

    @Test
    void modifierUneChaineTraceLesAnciennesEtNouvellesValeurs() throws Exception {
        Fixture f = fixture("CA-RENOM");
        Application autre = new Application();
        autre.setCode("CA-RENOM-2");
        autre.setName("CA-RENOM-2");
        autre = applicationRepository.save(autre);
        Long ancienneApp = f.chain.getApplication().getId();

        mvc.perform(put("/api/v1/chains/" + f.chain.getId()).header("X-Operator", "frank")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"applicationId\":" + autre.getId() + ",\"name\":\"chaine-renommee\","
                                + "\"description\":\"desc\"}"))
                .andExpect(status().isOk());

        assertThat(unique(f.chain, "UPDATE_CHAIN").getDetails())
                .contains("name chaine-CA-RENOM → chaine-renommee")
                .contains("applicationId " + ancienneApp + " → " + autre.getId())
                .contains("description null → desc");
    }

    /** Une production passée avec un run par étape donnée. */
    private void historique(Chain chain, ChainStep... etapes) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now().minusDays(1));
        prod.setStatus(ProductionStatus.DONE_OK);
        prod = productionRepository.save(prod);
        for (ChainStep e : etapes) {
            Run run = new Run();
            run.setProduction(prod);
            run.setChainStep(e);
            run.setJob(e.getJob());
            run.setStatus(RunStatus.DONE_OK);
            run.setAttempt(1);
            runRepository.save(run);
        }
    }

    private long version(Chain chain) {
        return chainRepository.findById(chain.getId()).orElseThrow().getVersion();
    }

    private AuditLog unique(Chain chain, String action) {
        List<AuditLog> logs = auditLogRepository.findAll().stream()
                .filter(l -> l.getAction().equals(action) && l.getTarget().equals("chain " + chain.getId()))
                .toList();
        assertThat(logs).as(action).hasSize(1);
        return logs.get(0);
    }

    private record Fixture(Chain chain, Job job, ChainStep a, ChainStep b) { }

    private Fixture fixture(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        return new Fixture(chain, job, etape(chain, job, "A", 1), etape(chain, job, "B", 2));
    }

    private ChainStep etape(Chain chain, Job job, String nom, int ordre) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        s.setOrderHint(ordre);
        return stepRepository.save(s);
    }

    private ChainDependency dependance(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(condition);
        return dependencyRepository.save(d);
    }
}
