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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Forcer OK un run en échec (spec §9 « Forcer OK »). */
@AutoConfigureMockMvc
class ForceOkTest extends AbstractPostgresTest {

    @Autowired OperatorService operatorService;
    @Autowired MockMvc mockMvc;
    @Autowired RunScheduler runScheduler;
    @Autowired com.homelab.app.scheduler.run.RunStateService runState;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired AuditLogRepository auditRepository;

    /** #265 (mode postgres) : motif obligatoire, statut attendu vérifié avant tout effet, motif dans l'audit. */
    @Test
    void forceOkStatutAttenduEtMotif() throws Exception {
        Fixture f = new Fixture("FORCE-GESTE", ProductionStatus.RUNNING);
        Run runB = f.run(f.step("B", "exit 1"), RunStatus.DONE_KO, 1, 1);
        mockMvc.perform(post("/api/v1/runs/{id}/force-ok", runB.getId()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("MOTIF_OBLIGATOIRE"));
        mockMvc.perform(post("/api/v1/runs/{id}/force-ok", runB.getId()).contentType("application/json")
                        .content("{\"motif\":\"x\",\"statutAttendu\":\"ABORTED\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_KO);
        mockMvc.perform(post("/api/v1/runs/{id}/force-ok", runB.getId()).contentType("application/json")
                        .content("{\"motif\":\"rejoué à la main\",\"statutAttendu\":\"DONE_KO\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));
        assertThat(auditRepository.findAll()).anySatisfy(l -> {
            assertThat(l.getAction()).isEqualTo("FORCE_OK_RUN");
            assertThat(l.getTarget()).isEqualTo("run " + runB.getId());
            assertThat(l.getMotif()).isEqualTo("rejoué à la main");
            assertThat(l.getRunId()).isEqualTo(runB.getId());
        });
        mockMvc.perform(post("/api/v1/runs/{id}/hold", runB.getId()).contentType("application/json")
                        .content("{\"motif\":\"" + "m".repeat(501) + "\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALIDE"));
    }

    @Test
    void forceOkDebloqueLAval() throws Exception {
        Fixture f = new Fixture("FORCE-AVAL", ProductionStatus.RUNNING);
        ChainStep b = f.step("B", "exit 1");
        ChainStep c = f.step("C", "true");
        f.dep(c, b, DependencyCondition.ON_SUCCESS);
        Run runB = f.run(b, RunStatus.DONE_KO, 1, 1);
        Run runC = f.run(c, RunStatus.WAITING, 0, null);

        mockMvc.perform(post("/api/v1/runs/{id}/force-ok", runB.getId()).contentType("application/json").content("{\"motif\":\"test\"}").header("X-Operator", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE_OK"));

        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
        runScheduler.advance();
        assertThat(runRepository.findById(runC.getId()).orElseThrow().getStatus())
                .as("l'aval ON_SUCCESS n'attend plus")
                .isIn(RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_OK);
    }

    @Test
    void forceOkSurProductionTermineeDebloqueLAval() throws Exception {
        Fixture f = new Fixture("FORCE-TERMINEE", ProductionStatus.DONE_KO);
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "exit 1");
        ChainStep c = f.step("C", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.dep(c, b, DependencyCondition.ON_SUCCESS);
        f.run(a, RunStatus.DONE_OK, 1, 0);
        Run runB = f.run(b, RunStatus.DONE_KO, 1, 1);
        Run runC = f.run(c, RunStatus.SKIPPED, 0, null);

        operatorService.forceOk(runB.getId(), "alice");

        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .as("la production close est rouverte").isNotEqualTo(ProductionStatus.DONE_KO);
        assertThat(runRepository.findById(runC.getId()).orElseThrow().getStatus())
                .as("l'aval n'est plus sauté")
                .isIn(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.DONE_OK);
        attendreProduction(f, ProductionStatus.DONE_OK);
        assertThat(runRepository.findById(runC.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void forceOkSurProductionTermineeGardeLesAutresEchecs() throws Exception {
        Fixture f = new Fixture("FORCE-AUTRES-KO", ProductionStatus.DONE_KO);
        ChainStep b1 = f.step("B1", "exit 1");
        ChainStep b2 = f.step("B2", "exit 1");
        ChainStep c = f.step("C", "true");
        f.dep(c, b1, DependencyCondition.ON_SUCCESS);
        f.dep(c, b2, DependencyCondition.ON_SUCCESS);
        Run runB1 = f.run(b1, RunStatus.DONE_KO, 1, 1);
        Run runB2 = f.run(b2, RunStatus.DONE_KO, 1, 1);
        Run runC = f.run(c, RunStatus.SKIPPED, 0, null);

        operatorService.forceOk(runB1.getId(), "alice");

        attendreProduction(f, ProductionStatus.DONE_KO);
        assertThat(runRepository.findById(runB1.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(runRepository.findById(runB2.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(runRepository.findById(runC.getId()).orElseThrow().getStatus())
                .as("B2 est toujours en échec : C reste sauté").isEqualTo(RunStatus.SKIPPED);

        // la reprise remet B2 et C en jeu mais ne touche pas au marquage « forcé » de B1 (historique)
        operatorService.resumeProduction(f.production.getId(), "alice");
        Run forceB1 = runRepository.findById(runB1.getId()).orElseThrow();
        assertThat(forceB1.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(forceB1.isForced()).isTrue();
    }

    @Test
    void forceOkSurProductionEnCoursDebloqueUnAvalDejaSaute() throws Exception {
        // branche longue X encore RUNNING (production RUNNING) ; A a échoué et B (ON_SUCCESS) est déjà sauté :
        // le moment normal où l'opérateur force A
        Fixture f = new Fixture("FORCE-ENCOURS", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "exit 1");
        ChainStep b = f.step("B", "true");
        ChainStep x = f.step("X", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        Run runA = f.run(a, RunStatus.DONE_KO, 1, 1);
        Run runB = f.run(b, RunStatus.SKIPPED, 0, null);
        Run runX = f.run(x, RunStatus.RUNNING, 1, null); // sans process : seul le test le termine

        operatorService.forceOk(runA.getId(), "alice");

        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus())
                .as("l'aval sauté repart").isNotEqualTo(RunStatus.SKIPPED);
        attendreRun(runB, RunStatus.DONE_OK);
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .as("X tourne encore : la production n'est pas close").isEqualTo(ProductionStatus.RUNNING);

        runState.markTerminal(runX, RunStatus.DONE_OK, 0, null, null);
        attendreProduction(f, ProductionStatus.DONE_OK);
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void finDeProductionConditionneeParLAbsenceDeRunActif() {
        Fixture f = new Fixture("CAS-TERMINAL", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true");
        f.run(a, RunStatus.DONE_OK, 1, 0);
        Run runB = f.run(b, RunStatus.WAITING, 0, null);
        Long id = f.production.getId();

        for (RunStatus actif : List.of(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.HELD)) {
            runB.setStatus(actif);
            runB = runRepository.save(runB);
            assertThat(runState.casProduction(id, ProductionStatus.RUNNING, ProductionStatus.DONE_OK, null, Instant.now()))
                    .as("run " + actif + " : pas de fin de production").isZero();
            assertThat(runState.casProduction(id, ProductionStatus.RUNNING, ProductionStatus.DONE_KO, null, Instant.now()))
                    .isZero();
        }
        assertThat(productionRepository.findById(id).orElseThrow().getStatus()).isEqualTo(ProductionStatus.RUNNING);

        runB.setStatus(RunStatus.SKIPPED);
        runRepository.save(runB);
        assertThat(runState.casProduction(id, ProductionStatus.RUNNING, ProductionStatus.DONE_OK, null, Instant.now()))
                .as("tous les runs terminés").isEqualTo(1);
        Production close = productionRepository.findById(id).orElseThrow();
        assertThat(close.getStatus()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(close.getEndedAt()).isNotNull();
    }

    @Test
    void passageEnCoursNonConditionne() {
        Fixture f = new Fixture("CAS-NONTERMINAL", ProductionStatus.PENDING);
        ChainStep a = f.step("A", "true");
        f.run(a, RunStatus.WAITING, 0, null);

        assertThat(runState.casProduction(f.production.getId(), ProductionStatus.PENDING, ProductionStatus.RUNNING,
                Instant.now(), null)).isEqualTo(1);
    }

    private void attendreRun(Run run, RunStatus attendu) throws InterruptedException {
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite
                && runRepository.findById(run.getId()).orElseThrow().getStatus() != attendu) {
            Thread.sleep(200);
            runScheduler.advance();
        }
        assertThat(runRepository.findById(run.getId()).orElseThrow().getStatus()).isEqualTo(attendu);
    }

    private void attendreProduction(Fixture f, ProductionStatus attendu) throws InterruptedException {
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite
                && productionRepository.findById(f.production.getId()).orElseThrow().getStatus() != attendu) {
            Thread.sleep(200);
            runScheduler.advance();
        }
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus()).isEqualTo(attendu);
    }

    @Test
    void forceOkDebloqueUneDependanceOnFailure() {
        // un run forcé compte comme DONE_OK : l'étape ON_FAILURE n'a plus lieu d'être jouée
        Fixture f = new Fixture("FORCE-ONFAIL", ProductionStatus.RUNNING);
        ChainStep b = f.step("B", "exit 1");
        ChainStep x = f.step("X", "true");
        f.dep(x, b, DependencyCondition.ON_FAILURE);
        Run runB = f.run(b, RunStatus.DONE_KO, 1, 1);
        Run runX = f.run(x, RunStatus.WAITING, 0, null);

        operatorService.forceOk(runB.getId(), "alice");
        runScheduler.advance();

        assertThat(runRepository.findById(runX.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void forceOkDetailTraceEtAudit() {
        Fixture f = new Fixture("FORCE-AUDIT", ProductionStatus.RUNNING);
        ChainStep b = f.step("B", "exit 1");
        Run runB = f.run(b, RunStatus.ABORTED, 1, 1);
        runB.setDetails("ABORTED par opérateur");
        runRepository.save(runB);

        operatorService.forceOk(runB.getId(), "bob");

        Run apres = runRepository.findById(runB.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(apres.isForced()).as("le run est marqué forcé").isTrue();
        assertThat(apres.getDetails()).contains("ABORTED par opérateur").contains("forcé par bob");
        assertThat(auditRepository.findAll()).anySatisfy(log -> {
            assertThat(log.getAction()).isEqualTo("FORCE_OK_RUN");
            assertThat(log.getTarget()).isEqualTo("run " + runB.getId());
            assertThat(log.getWho()).isEqualTo("bob");
        });
    }

    @Test
    void forceOkRefuseSurRunReussi() throws Exception {
        Fixture f = new Fixture("FORCE-REFUS", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.DONE_OK, 1, 0);

        mockMvc.perform(post("/api/v1/runs/{id}/force-ok", runA.getId()).contentType("application/json").content("{\"motif\":\"test\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isNotEmpty());

        assertThat(runRepository.findById(runA.getId()).orElseThrow().getDetails()).isNull();
        assertThat(auditRepository.findAll()).noneSatisfy(log ->
                assertThat(log.getTarget()).isEqualTo("run " + runA.getId()));
    }

    /** Jeu de données : une application, une chaîne et sa production, des étapes SHELL. */
    private class Fixture {
        final Environment app;
        final Chain chain;
        final Production production;
        int ordre = 0;

        Fixture(String code, ProductionStatus statut) {
            Environment a = new Environment();
            a.setCode(code);
            app = environmentRepository.save(a);
            Chain c = new Chain();
            c.setEnvironment(app);
            c.setName("chaine-" + code);
            chain = chainRepository.save(c);
            Production p = new Production();
            p.setChain(chain);
            p.setDateProduction(LocalDate.now());
            p.setStatus(statut);
            p.setStartedAt(Instant.now().minusSeconds(600));
            if (statut == ProductionStatus.DONE_KO || statut == ProductionStatus.DONE_OK) {
                p.setEndedAt(Instant.now().minusSeconds(60));
            }
            production = productionRepository.save(p);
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

        Run run(ChainStep step, RunStatus statut, int tentative, Integer exitCode) {
            Run r = new Run();
            r.setProduction(production);
            r.setChainStep(step);
            r.setJob(step.getJob());
            r.setStatus(statut);
            r.setAttempt(tentative);
            r.setExitCode(exitCode);
            r.setScheduledAt(Instant.now().minusSeconds(600));
            if (statut != RunStatus.WAITING && statut != RunStatus.PENDING) {
                r.setStartedAt(Instant.now().minusSeconds(300));
            }
            if (statut == RunStatus.DONE_OK || statut == RunStatus.DONE_KO || statut == RunStatus.SKIPPED) {
                r.setEndedAt(Instant.now().minusSeconds(120));
                if (statut == RunStatus.DONE_KO) {
                    r.setNextAttemptAt(Instant.now().minusSeconds(200));
                }
            }
            return runRepository.save(r);
        }
    }
}
