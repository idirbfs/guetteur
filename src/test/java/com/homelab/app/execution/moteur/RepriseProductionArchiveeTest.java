package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Une production close d'avant la bascule (tables production/run) est rechargée dans le magasin quand l'opérateur agit. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
@AutoConfigureMockMvc
class RepriseProductionArchiveeTest {

    @Autowired MoteurRedis moteur;
    @Autowired MagasinExecutions magasin;
    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    private Production archivee(String code, RunStatus statutRun) {
        Environment env = new Environment();
        env.setCode(code);
        env = environments.save(env);
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName("chaine-" + code);
        c = chaines.save(c);
        Job job = new Job();
        job.setChainId(c.getId());
        job.setName("a");
        job.setType(JobType.SIMULE);
        job.setTaskPayload("{\"dureeMs\":20}");
        job = jobs.save(job);
        ChainStep e = new ChainStep();
        e.setChain(c);
        e.setJob(job);
        e.setName("a");
        e = etapes.save(e);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 1));
        p.setStatus(statutRun == RunStatus.DONE_OK ? ProductionStatus.DONE_OK : ProductionStatus.DONE_KO);
        p.setEndedAt(Instant.now());
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(e);
        r.setJob(job);
        r.setStatus(statutRun);
        r.setAttempt(1);
        runs.save(r);
        return p;
    }

    @Test
    void repriseDUneProductionArchiveeLaRechargeEtLeMoteurLaTermine() throws Exception {
        Production p = archivee("ARCH-REPRISE", RunStatus.DONE_KO);
        assertThat(magasin.production(p.getId())).isEmpty();

        mvc.perform(post("/api/v1/productions/{id}/resume", p.getId()).header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));

        assertThat(magasin.production(p.getId()).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(magasin.epoch(p.getId())).isEqualTo(2); // rechargement puis réouverture
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite && magasin.production(p.getId()).orElseThrow().statut() != ProductionStatus.DONE_OK) {
            moteur.cycle();
            Thread.sleep(30);
        }
        assertThat(magasin.production(p.getId()).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(magasin.aArchiver()).contains(p.getId());
        // la table postgres n'a pas bougé
        assertThat(productions.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void uneActionRefuseeSurUneProductionArchiveeNeLaLaissePasDansLeMagasin() throws Exception {
        Production p = archivee("ARCH-REFUS", RunStatus.DONE_OK);
        Long runId = runs.findByProductionId(p.getId()).get(0).getId();

        mvc.perform(post("/api/v1/runs/{id}/force-ok", runId).contentType("application/json").content("{\"motif\":\"test\"}")).andExpect(status().isConflict());
        mvc.perform(post("/api/v1/productions/{id}/resume", p.getId())).andExpect(status().isConflict());

        assertThat(magasin.production(p.getId())).as("rechargée puis retirée").isEmpty();
        assertThat(magasin.runs(p.getId())).isEmpty();
    }

    @Test
    void forcerOkSurUnRunArchiveRetrouveLaProductionParLeRun() throws Exception {
        Production p = archivee("ARCH-FORCE", RunStatus.DONE_KO);
        Long runId = runs.findByProductionId(p.getId()).get(0).getId();

        mvc.perform(post("/api/v1/runs/{id}/force-ok", runId).contentType("application/json").content("{\"motif\":\"test\"}").header("X-Operator", "bob"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));

        assertThat(magasin.production(p.getId()).orElseThrow().statut()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(magasin.estForce(p.getId(), runId)).isTrue();
    }
}
