package com.homelab.app;

import com.homelab.app.domain.Environment;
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
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.web.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Saut d'étape par l'opérateur : run sauté compté comme terminé, saut prévu pour une date à venir. */
@AutoConfigureMockMvc
class SautEtapeTest extends AbstractPostgresTest {

    @Autowired OperatorService operatorService;
    @Autowired MockMvc mockMvc;
    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired AuditLogRepository auditRepository;
    @Autowired com.homelab.app.scheduler.TriggerScheduler triggerScheduler;
    @Autowired com.homelab.app.repository.JobTriggerRepository triggerRepository;
    @Autowired com.homelab.app.scheduler.SchedulerProperties properties;

    @Test
    void sautDebloqueLesSuccesseursOnSuccessEtLaissePasserOnFailure() throws Exception {
        Fixture f = new Fixture("SAUT-AVAL", ProductionStatus.RUNNING, LocalDate.now());
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true");
        ChainStep c = f.step("C", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.dep(c, a, DependencyCondition.ON_FAILURE);
        Run runA = f.run(a, RunStatus.HELD);
        Run runB = f.run(b, RunStatus.WAITING);
        Run runC = f.run(c, RunStatus.WAITING);

        mockMvc.perform(post("/api/v1/runs/{id}/skip", runA.getId()).contentType("application/json").content("{\"motif\":\"test\"}").header("X-Operator", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SKIPPED"))
                .andExpect(jsonPath("$.skippedByOperator").value(true));

        runScheduler.advance();
        assertThat(statut(runB)).as("ON_SUCCESS : le saut compte comme terminé").isIn(RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_OK);
        assertThat(statut(runC)).as("ON_FAILURE : non joué").isEqualTo(RunStatus.SKIPPED);
        assertThat(runRepository.findById(runA.getId()).orElseThrow().getDetails()).contains("sauté par l'opérateur alice");
        List<AuditLog> audit = auditRepository.findAll();
        assertThat(audit).anyMatch(l -> "SKIP_RUN".equals(l.getAction()) && ("run " + runA.getId()).equals(l.getTarget()));
    }

    @Test
    void sautDoubleMappingEtRefusSurRunTermine() throws Exception {
        Fixture f = new Fixture("SAUT-REFUS", ProductionStatus.RUNNING, LocalDate.now());
        ChainStep a = f.step("A", "true");
        Run fini = f.run(a, RunStatus.DONE_KO);
        assertThatThrownBy(() -> operatorService.skipRun(fini.getId(), "alice")).isInstanceOf(ConflictException.class);
        mockMvc.perform(post("/api/v1/runs/{id}/skip", fini.getId()).contentType("application/json").content("{\"motif\":\"test\"}")).andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/runs/{id}/skip", 987654321L).contentType("application/json").content("{\"motif\":\"test\"}")).andExpect(status().isNotFound());
    }

    @Test
    void lAvalSauteParPropagationResteEnEchecPourOnFailure() throws Exception {
        // le SKIPPED de propagation n'est pas un saut opérateur : il reste un échec pour ON_FAILURE
        Fixture f = new Fixture("SAUT-PROPAGATION", ProductionStatus.RUNNING, LocalDate.now());
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true");
        ChainStep c = f.step("C", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.dep(c, b, DependencyCondition.ON_FAILURE);
        f.run(a, RunStatus.DONE_KO);
        Run runB = f.run(b, RunStatus.WAITING);
        Run runC = f.run(c, RunStatus.WAITING);

        runScheduler.advance();
        runScheduler.advance();

        assertThat(statut(runB)).isEqualTo(RunStatus.SKIPPED);
        assertThat(runRepository.findById(runB.getId()).orElseThrow().isSkippedByOperator()).isFalse();
        assertThat(statut(runC)).as("B sauté par propagation = échec : C ON_FAILURE est joué")
                .isIn(RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_OK);
    }

    @Test
    void repriseEtForcageConserventLeSautOperateurMaisPasLaRelanceComplete() throws Exception {
        Fixture f = new Fixture("SAUT-REPRISE", ProductionStatus.RUNNING, LocalDate.now());
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "exit 1");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        Run runA = f.run(a, RunStatus.HELD);
        operatorService.skipRun(runA.getId(), "alice");
        Run runB = f.run(b, RunStatus.DONE_KO);
        productionRepository.findById(f.production.getId()).ifPresent(p -> {
            p.setStatus(ProductionStatus.DONE_KO);
            p.setEndedAt(Instant.now());
            productionRepository.save(p);
        });

        operatorService.resumeProduction(f.production.getId(), "alice");
        assertThat(statut(runA)).as("la reprise conserve le saut").isEqualTo(RunStatus.SKIPPED);
        assertThat(statut(runB)).isIn(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_KO);

        attendre(f, ProductionStatus.DONE_KO);
        operatorService.rerunProduction(f.production.getId(), "alice");
        assertThat(runRepository.findById(runA.getId()).orElseThrow().isSkippedByOperator())
                .as("la relance complète efface le saut").isFalse();
    }

    @Test
    void sautPrevuPourUneDateFutureFaitNaitreLeRunSaute() throws Exception {
        LocalDate date = LocalDate.now(java.time.ZoneId.of(properties.getTimezone())).plusDays(3);
        Fixture f = new Fixture("SAUT-PREVU", null, date);
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);

        mockMvc.perform(post("/api/v1/chain-steps/{id}/planned-skips", a.getId()).header("X-Operator", "alice")
                        .contentType(APPLICATION_JSON).content("{\"dateProduction\":\"" + date + "\"}"))
                .andExpect(status().isOk());
        // idempotent
        mockMvc.perform(post("/api/v1/chain-steps/{id}/planned-skips", a.getId())
                        .contentType(APPLICATION_JSON).content("{\"dateProduction\":\"" + date + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/chain-steps/{id}/planned-skips", a.getId()))
                .andExpect(jsonPath("$.length()").value(1));

        // la production de cette date est créée par le moteur : le run de A naît sauté, B n'attend pas
        Production p = f.creerProductionParLeMoteur(date);
        List<Run> runs = runRepository.findByProductionId(p.getId());
        Run runA = runs.stream().filter(r -> r.getChainStep().getId().equals(a.getId())).findFirst().orElseThrow();
        assertThat(runA.getStatus()).isEqualTo(RunStatus.SKIPPED);
        assertThat(runA.isSkippedByOperator()).isTrue();
        mockMvc.perform(get("/api/v1/chain-steps/{id}/planned-skips", a.getId())).andExpect(jsonPath("$.length()").value(0));
        runScheduler.advance();
        Run runB = runRepository.findByProductionId(p.getId()).stream()
                .filter(r -> r.getChainStep().getId().equals(b.getId())).findFirst().orElseThrow();
        assertThat(runB.getStatus()).isIn(RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_OK);

        // production existante : saut prévu refusé ; annulation d'un saut absent : 404
        mockMvc.perform(post("/api/v1/chain-steps/{id}/planned-skips", a.getId())
                        .contentType(APPLICATION_JSON).content("{\"dateProduction\":\"" + date + "\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/chain-steps/{id}/planned-skips/{d}", a.getId(), date.plusDays(1)))
                .andExpect(status().isNotFound());
    }

    private RunStatus statut(Run run) {
        return runRepository.findById(run.getId()).orElseThrow().getStatus();
    }

    private void attendre(Fixture f, ProductionStatus cible) throws Exception {
        for (int i = 0; i < 100; i++) {
            runScheduler.advance();
            if (productionRepository.findById(f.production.getId()).orElseThrow().getStatus() == cible) {
                return;
            }
            Thread.sleep(100);
        }
    }

    private class Fixture {
        final Environment app;
        final Chain chain;
        final Production production;
        final LocalDate date;
        int ordre = 0;

        Fixture(String code, ProductionStatus statut, LocalDate date) {
            this.date = date;
            Environment a = new Environment();
            a.setCode(code);
            app = environmentRepository.save(a);
            Chain c = new Chain();
            c.setEnvironment(app);
            c.setName("chaine-" + code);
            chain = chainRepository.save(c);
            if (statut == null) {
                production = null;
            } else {
                Production p = new Production();
                p.setChain(chain);
                p.setDateProduction(date);
                p.setStatus(statut);
                p.setStartedAt(Instant.now().minusSeconds(600));
                production = productionRepository.save(p);
            }
        }

        ChainStep step(String nom, String commande) {
            Job job = new Job();
            job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
            job.setName(chain.getName() + "-" + nom);
            job.setType(JobType.SHELL);
            job.setTaskPayload(commande);
            job = jobRepository.save(job);
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(job);
            s.setName(nom);
            s.setOrderHint(ordre++);
            return stepRepository.save(s);
        }

        void dep(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
            ChainDependency d = new ChainDependency();
            d.setStep(step);
            d.setDependsOnStep(prerequis);
            d.setCondition(condition);
            dependencyRepository.save(d);
        }

        Run run(ChainStep step, RunStatus statut) {
            Run r = new Run();
            r.setProduction(production);
            r.setChainStep(step);
            r.setJob(step.getJob());
            r.setStatus(statut);
            r.setAttempt(0);
            r.setScheduledAt(Instant.now().minusSeconds(600));
            if (statut == RunStatus.DONE_KO) {
                r.setExitCode(1);
                r.setStartedAt(Instant.now().minusSeconds(300));
                r.setEndedAt(Instant.now().minusSeconds(120));
            }
            return runRepository.save(r);
        }

        /** Crée la production par le chemin du moteur (lancement d'un déclencheur à décalage +3 jours). */
        Production creerProductionParLeMoteur(LocalDate jour) {
            com.homelab.app.domain.JobTrigger t = new com.homelab.app.domain.JobTrigger();
            t.setTargetType(com.homelab.app.domain.TargetType.CHAIN);
            t.setTargetId(chain.getId());
            t.setScheduleType(com.homelab.app.domain.ScheduleType.MANUAL);
            t.setProductionDateOffset(3);
            t.setEnabled(true);
            t = triggerRepository.save(t);
            return triggerScheduler.fireNow(t, Instant.now());
        }
    }
}
