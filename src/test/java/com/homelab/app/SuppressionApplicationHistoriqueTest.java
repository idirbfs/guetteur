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
 * #121 : supprimer une application qui a des exécutions répondait 500 (clé étrangère {@code run.chain_step_id}).
 * Sans option : 409 explicite ; avec {@code ?historique=supprimer} : productions et runs supprimés avec elle, sauf
 * production encore active (409).
 */
@SpringBootTest
@AutoConfigureMockMvc
class SuppressionApplicationHistoriqueTest {

    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired JdbcTemplate jdbc;

    @Test
    void sansOptionUneApplicationAvecDesRunsRepond409EtResteIntacte() throws Exception {
        Chain chain = applicationAvecUneProduction("HIST-409", ProductionStatus.DONE_KO, RunStatus.DONE_KO);

        mvc.perform(delete("/api/v1/chains/" + chain.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("historique=supprimer")));

        assertThat(chainRepository.existsById(chain.getId())).isTrue();
        assertThat(productionRepository.compterLesRunsDeLaChaine(chain.getId())).isEqualTo(1);
    }

    @Test
    void avecHistoriqueSupprimerToutEstSupprimeEtAudite() throws Exception {
        Chain chain = applicationAvecUneProduction("HIST-OK", ProductionStatus.DONE_OK, RunStatus.DONE_OK);

        mvc.perform(delete("/api/v1/chains/" + chain.getId()).param("historique", "supprimer"))
                .andExpect(status().isOk());

        assertThat(chainRepository.existsById(chain.getId())).isFalse();
        assertThat(productionRepository.compterDeLaChaine(chain.getId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from audit_log where action = 'DELETE_CHAIN' and target = ?"
                + " and details like '%historique (1 production(s), 1 run(s))%'", Long.class, "chain " + chain.getId()))
                .isEqualTo(1);
    }

    @Test
    void uneProductionEnCoursEmpecheLaSuppressionDeLHistorique() throws Exception {
        Chain chain = applicationAvecUneProduction("HIST-ACTIVE", ProductionStatus.RUNNING, RunStatus.RUNNING);

        mvc.perform(delete("/api/v1/chains/" + chain.getId()).param("historique", "supprimer"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(containsString("en cours")));

        assertThat(chainRepository.existsById(chain.getId())).isTrue();
    }

    @Test
    void valeurInconnueDeHistoriqueRepond400() throws Exception {
        Chain chain = applicationAvecUneProduction("HIST-400", ProductionStatus.DONE_OK, RunStatus.DONE_OK);

        mvc.perform(delete("/api/v1/chains/" + chain.getId()).param("historique", "oui"))
                .andExpect(status().isBadRequest());

        assertThat(chainRepository.existsById(chain.getId())).isTrue();
    }

    /** Application d'une étape (job SHELL) avec une production et son run, aux statuts donnés. */
    private Chain applicationAvecUneProduction(String code, ProductionStatus prodStatus, RunStatus runStatus) {
        Environment env = new Environment();
        env.setCode(code);
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("app-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName("E1");
        step = stepRepository.save(step);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(prodStatus);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setChainStep(step);
        run.setStatus(runStatus);
        run.setAttempt(1);
        runRepository.save(run);
        return chain;
    }
}
