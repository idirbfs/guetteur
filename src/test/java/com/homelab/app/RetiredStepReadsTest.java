package com.homelab.app;

import com.homelab.app.domain.Application;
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
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Les lectures de conception ignorent les étapes retirées, sauf demande explicite. */
@SpringBootTest
@AutoConfigureMockMvc
class RetiredStepReadsTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    @Test
    void listeSansRetireesParDefaut() throws Exception {
        Fixture f = chaine("RR-DEFAUT");

        mvc.perform(get("/api/v1/chains/" + f.chain.getId() + "/steps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].name").value("A"))
                .andExpect(jsonPath("$[1].name").value("C"));
        mvc.perform(get("/api/chains/" + f.chain.getId() + "/dependencies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void includeRetiredLesInclut() throws Exception {
        Fixture f = chaine("RR-INCLUS");

        mvc.perform(get("/api/v1/chains/" + f.chain.getId() + "/steps?includeRetired=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
        mvc.perform(get("/api/v1/chains/" + f.chain.getId() + "/dependencies?includeRetired=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));
    }

    @Test
    void cycleIgnoreLesRetirees() throws Exception {
        Fixture f = chaine("RR-CYCLE");

        // C -> B(retirée) -> A existe ; « A dépend de C » ne ferme un cycle que via l'étape retirée
        mvc.perform(post("/api/v1/chains/" + f.chain.getId() + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepId\":" + f.a.getId() + ",\"dependsOnStepId\":" + f.c.getId() + "}"))
                .andExpect(status().isOk());
    }

    @Test
    void dependanceVersEtapeRetireeRefusee() throws Exception {
        Fixture f = chaine("RR-REFUS");

        mvc.perform(post("/api/v1/chains/" + f.chain.getId() + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepId\":" + f.a.getId() + ",\"dependsOnStepId\":" + f.b.getId() + "}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/chains/" + f.chain.getId() + "/dependencies")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"stepId\":" + f.b.getId() + ",\"dependsOnStepId\":" + f.a.getId() + "}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void relanceCompleteNeCreePasDeRunPourUneEtapeRetiree() throws Exception {
        Fixture f = chaine("RR-RERUN");
        Production prod = new Production();
        prod.setChain(f.chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.DONE_OK);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        Run runA = new Run();
        runA.setProduction(prod);
        runA.setJob(f.a.getJob());
        runA.setChainStep(f.a);
        runA.setStatus(RunStatus.DONE_OK);
        runA.setAttempt(1);
        runA = runRepository.save(runA);

        mvc.perform(post("/api/v1/productions/" + prod.getId() + "/rerun"))
                .andExpect(status().isOk());

        assertThat(runRepository.findByProductionId(prod.getId()))
                .extracting(r -> r.getChainStep().getName())
                .as("B est retirée : aucun run ne doit être créé pour elle")
                .doesNotContain("B");
        // A est remise en jeu : pas encore terminée, ou déjà relancée et finie dans la même passe que sa promotion
        // (started_at, absent de la fixture, n'est posé que par la relance)
        Run relue = runRepository.findById(runA.getId()).orElseThrow();
        assertThat(relue.getStatus() != RunStatus.DONE_OK || relue.getStartedAt() != null)
                .as("A doit être relancée par la relance complète").isTrue();
    }

    private record Fixture(Chain chain, ChainStep a, ChainStep b, ChainStep c) { }

    /** Construit B -> A et C -> B (B dépend de A, C dépend de B), avec B retirée. */
    private Fixture chaine(String code) {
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

        ChainStep a = etape(chain, job, "A", 1);
        ChainStep b = etape(chain, job, "B", 2);
        ChainStep c = etape(chain, job, "C", 3);
        dependance(b, a);
        dependance(c, b);
        b.setRetired(true);
        b = stepRepository.save(b);
        return new Fixture(chain, a, b, c);
    }

    private ChainStep etape(Chain chain, Job job, String nom, int ordre) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        s.setOrderHint(ordre);
        return stepRepository.save(s);
    }

    private void dependance(ChainStep step, ChainStep prerequis) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(DependencyCondition.ON_SUCCESS);
        dependencyRepository.save(d);
    }
}
