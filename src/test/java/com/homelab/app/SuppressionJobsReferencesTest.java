package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code run.job_id} et {@code job.copie_de} référencent {@code job(id)} sans cascade : supprimer une application ou
 * un job qu'un run (d'une autre application) désigne répond 409 ; une simple trace {@code copie_de} est mise à nul.
 */
@SpringBootTest
@AutoConfigureMockMvc
class SuppressionJobsReferencesTest {

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository steps;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    private Chain chaine(Environment env, String nom) {
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName(nom);
        return chains.save(c);
    }

    private Job job(Chain c, String nom) {
        Job j = new Job();
        j.setChainId(c.getId());
        j.setName(nom);
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        return jobs.save(j);
    }

    @Test
    void suppressionRefuseSiUnRunDUneAutreApplicationDesigneUnJob() throws Exception {
        Environment env = new Environment();
        env.setCode("SUP_REF_" + System.nanoTime());
        env = environments.save(env);
        Chain a = chaine(env, "a");
        Chain b = chaine(env, "b");
        Job ja = job(a, "job-original");
        Job copie = job(b, "job-copie-trace");
        jdbc.update("update job set copie_de = ? where id = ?", ja.getId(), copie.getId());
        Job jb = job(b, "job-b");
        ChainStep etape = new ChainStep();
        etape.setChain(b);
        etape.setJob(jb);
        etape.setName("S");
        etape = steps.save(etape);
        Production prod = new Production();
        prod.setChain(b);
        prod.setDateProduction(LocalDate.of(2041, 1, 1));
        prod.setStatus(ProductionStatus.DONE_OK);
        prod.setStartedAt(Instant.now());
        prod = productions.save(prod);
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(ja); // run d'une autre application sur le job original de l'application a
        r.setChainStep(etape);
        r.setStatus(RunStatus.DONE_OK);
        r.setAttempt(1);
        runs.saveAndFlush(r);

        mockMvc.perform(delete("/api/v1/chains/" + a.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error", containsString("job-original")))
                .andExpect(jsonPath("$.error", containsString("autre application")));
        assertThat(chains.existsById(a.getId())).isTrue();
        assertThat(jobs.existsById(ja.getId())).isTrue();

        mockMvc.perform(delete("/api/v1/jobs/" + ja.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error", containsString("job-original")));
        assertThat(jobs.existsById(ja.getId())).isTrue();
        assertThat(jdbc.queryForObject("select copie_de from job where id = ?", Long.class, copie.getId()))
                .isEqualTo(ja.getId());
    }

    @Test
    void suppressionMetLaTraceCopieDeANul() throws Exception {
        Environment env = new Environment();
        env.setCode("SUP_COPIE_" + System.nanoTime());
        env = environments.save(env);
        Chain a = chaine(env, "a");
        Chain b = chaine(env, "b");
        Job original = job(a, "orig");
        Job copie = job(b, "copie");
        jdbc.update("update job set copie_de = ? where id = ?", original.getId(), copie.getId());

        mockMvc.perform(delete("/api/v1/jobs/" + original.getId())).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select copie_de from job where id = ?", Long.class, copie.getId())).isNull();

        Job original2 = job(a, "orig2");
        jdbc.update("update job set copie_de = ? where id = ?", original2.getId(), copie.getId());
        mockMvc.perform(delete("/api/v1/chains/" + a.getId())).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("select copie_de from job where id = ?", Long.class, copie.getId())).isNull();
    }
}
