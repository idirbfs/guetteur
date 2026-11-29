package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #279 : GET /chains/{id}/steps répondait 500 (« Could not initialize proxy Environment - no session ») car la sérialisation
 * de l'étape lit {@code chain.environmentCode} après la fermeture de la session (open-in-view désactivé). Le test n'est pas
 * transactionnel, comme la production : une transaction de test cacherait le défaut.
 */
@SpringBootTest(properties = "spring.jpa.open-in-view=false")
@AutoConfigureMockMvc
class EtapesJsonHorsSessionTest {

    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired MockMvc mvc;

    @Test
    void lesEtapesSeSerialisentHorsSessionAvecLEnvironnementDeLaChaine() throws Exception {
        Environment env = new Environment();
        env.setCode("ETAPES-JSON");
        env = environmentRepository.save(env);
        Chain chain = JobsDeTest.chaineNommee(chainRepository, env, "ETAPES-JSON");
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("j");
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName("A");
        stepRepository.save(step);

        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("A"))
                .andExpect(jsonPath("$[0].chain.environmentCode").value("ETAPES-JSON"));
        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps?includeRetired=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].chain.environmentCode").value("ETAPES-JSON"));
    }
}
