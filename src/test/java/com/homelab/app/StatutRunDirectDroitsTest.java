package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Sécurité activée : « Modifier le statut » exige PRODUCTION:EXECUTE sur l'application du run. */
@AutoConfigureMockMvc
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class StatutRunDirectDroitsTest extends AbstractPostgresTest {

    private static final AtomicInteger N = new AtomicInteger();

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired MockMvc mvc;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ProductionRepository productionRepository;

    private Run run(String code) {
        Environment a = environmentRepository.save(new Environment(code));
        Chain c = new Chain();
        c.setEnvironment(a);
        c.setName("chaine-" + code);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.now());
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        p = productionRepository.save(p);
        Job job = new Job();
        job.setChainId(c.getId());
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("A");
        s = stepRepository.save(s);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(job);
        r.setStatus(RunStatus.WAITING);
        r.setAttempt(0);
        return runRepository.save(r);
    }

    @Test
    void sansDroitExecuteInterdit() throws Exception {
        String code = "SRD" + N.incrementAndGet();
        Run r = run(code);
        var lecteur = new DroitsDeTest(contexte).utilisateur("lecteur-" + code, "APP:" + r.getProduction().getChain().getId() + ":PRODUCTION:READ");

        mvc.perform(post("/api/v1/runs/{id}/statut", r.getId()).with(lecteur)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"statut\":\"DONE_OK\"}"))
                .andExpect(status().isForbidden());

        assertThat(runRepository.findById(r.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void avecDroitExecuteAutorise() throws Exception {
        String code = "SRD" + N.incrementAndGet();
        Run r = run(code);
        var operateur = new DroitsDeTest(contexte).utilisateur("operateur-" + code, "APP:" + r.getProduction().getChain().getId() + ":PRODUCTION:EXECUTE");

        mvc.perform(post("/api/runs/{id}/statut", r.getId()).with(operateur)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"statut\":\"DONE_OK\"}"))
                .andExpect(status().isOk());

        assertThat(runRepository.findById(r.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
    }
}
