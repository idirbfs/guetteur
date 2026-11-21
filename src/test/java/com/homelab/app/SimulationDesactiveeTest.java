package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.executors.SimuleExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Réglage coupé (défaut en production) : ni exécuteur ni création de job SIMULE, un run existant échoue. */
@SpringBootTest(properties = "scheduler.simulation.enabled=false")
@AutoConfigureMockMvc
class SimulationDesactiveeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mockMvc;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired RunScheduler runScheduler;

    @Test
    void aucunExecuteurSansLeReglage() {
        assertThat(contexte.getBeanNamesForType(SimuleExecutor.class)).isEmpty();
    }

    @Test
    void laCreationDUnJobSimuleEstRefusee() throws Exception {
        Chain c = chaine();
        mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("chainId", c.getId(), "name", "sim", "type", "SIMULE",
                                "taskPayload", "{}"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("scheduler.simulation.enabled")));
    }

    @Test
    void unRunSimuleExistantEchoue() {
        Chain c = chaine();
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.now());
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        p = productionRepository.save(p);
        Job job = new Job();
        job.setChainId(c.getId());
        job.setName("sim-" + System.nanoTime());
        job.setType(JobType.SIMULE);
        job.setTaskPayload("{}");
        job = jobRepository.save(job);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        r = runRepository.save(r);

        runScheduler.advance();

        Run relu = runRepository.findById(r.getId()).orElseThrow();
        assertThat(relu.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(relu.getDetails()).contains("Aucun exécuteur disponible pour le type SIMULE");
    }

    private Chain chaine() {
        Environment e = new Environment();
        e.setCode("SIMOFF" + System.nanoTime());
        e = environmentRepository.save(e);
        Chain c = new Chain();
        c.setEnvironment(e);
        c.setName("chaine-simoff");
        return chainRepository.save(c);
    }
}
