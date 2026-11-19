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
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.web.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Reprise d'une production à partir des runs en échec (spec §9 « Reprise »).
 * Sur un vrai PostgreSQL : la double reprise simultanée exige une vraie sémantique de verrou de ligne.
 */
@AutoConfigureMockMvc
class ResumeProductionTest extends AbstractPostgresTest {

    @Autowired OperatorService operatorService;
    @Autowired MockMvc mockMvc;
    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired AuditLogRepository auditRepository;

    @Test
    void repriseConserveLesRunsReussis() {
        // B attend aussi H, maintenu (HELD) : l'avancement après commit laisse B et C en WAITING,
        // on observe donc l'état produit par la reprise elle-même
        Fixture f = new Fixture("RESUME-CONSERVE", ProductionStatus.DONE_KO);
        ChainStep a = f.step("A", "true");
        ChainStep h = f.step("H", "true");
        ChainStep b = f.step("B", "exit 1");
        ChainStep c = f.step("C", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.dep(b, h, DependencyCondition.ON_SUCCESS);
        f.dep(c, b, DependencyCondition.ON_SUCCESS);
        Run runA = f.run(a, RunStatus.DONE_OK, 1, 0);
        Run runB = f.run(b, RunStatus.DONE_KO, 2, 1);
        Run runC = f.run(c, RunStatus.SKIPPED, 0, null);
        Run runH = f.run(h, RunStatus.HELD, 0, null);
        Instant finA = runRepository.findById(runA.getId()).orElseThrow().getEndedAt();

        Production reprise = operatorService.resumeProduction(f.production.getId(), "alice");

        assertThat(reprise.getStatus()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.RUNNING);
        Run apresA = runRepository.findById(runA.getId()).orElseThrow();
        assertThat(apresA.getStatus()).as("un run réussi n'est pas rejoué").isEqualTo(RunStatus.DONE_OK);
        assertThat(apresA.getAttempt()).isEqualTo(1);
        assertThat(apresA.getExitCode()).isEqualTo(0);
        assertThat(apresA.getEndedAt()).isEqualTo(finA);
        for (Run r : List.of(runB, runC)) {
            Run apres = runRepository.findById(r.getId()).orElseThrow();
            assertThat(apres.getStatus()).as("run %s", r.getId()).isEqualTo(RunStatus.WAITING);
            assertThat(apres.getAttempt()).isZero();
            assertThat(apres.getExitCode()).isNull();
            assertThat(apres.getEndedAt()).isNull();
            assertThat(apres.getNextAttemptAt()).isNull();
        }
        assertThat(runRepository.findById(runH.getId()).orElseThrow().getStatus())
                .as("un run maintenu n'est pas touché").isEqualTo(RunStatus.HELD);
        assertThat(runRepository.findByProductionId(f.production.getId())).as("aucun run créé").hasSize(4);
        assertThat(auditRepository.findAll())
                .anySatisfy(log -> {
                    assertThat(log.getAction()).isEqualTo("RESUME_PRODUCTION");
                    assertThat(log.getTarget()).isEqualTo("production " + f.production.getId());
                    assertThat(log.getWho()).isEqualTo("alice");
                });
    }

    @Test
    void repriseReevalueLesConditionsOnFailure() throws Exception {
        // A réussi ; B (après A) a échoué ; X ne tourne que si A échoue : il avait été sauté.
        Fixture f = new Fixture("RESUME-ONFAILURE", ProductionStatus.DONE_KO);
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true"); // corrigé : réussit à la reprise
        ChainStep x = f.step("X", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.dep(x, a, DependencyCondition.ON_FAILURE);
        f.run(a, RunStatus.DONE_OK, 1, 0);
        Run runB = f.run(b, RunStatus.DONE_KO, 1, 1);
        Run runX = f.run(x, RunStatus.SKIPPED, 0, null);

        operatorService.resumeProduction(f.production.getId(), "alice");

        // le moteur réévalue : A est DONE_OK, la condition ON_FAILURE de X n'est pas remplie
        assertThat(runRepository.findById(runX.getId()).orElseThrow().getStatus())
                .as("une étape ON_FAILURE dont la condition n'est pas remplie est de nouveau sautée")
                .isEqualTo(RunStatus.SKIPPED);
        // B est rejoué (exécution SHELL réelle) puis la production se termine en succès
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite
                && productionRepository.findById(f.production.getId()).orElseThrow().getStatus() != ProductionStatus.DONE_OK) {
            Thread.sleep(200);
            runScheduler.advance();
        }
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(runRepository.findById(runX.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.SKIPPED);
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void repriseRefuseeSiRunEnCours() throws Exception {
        Fixture f = new Fixture("RESUME-ENCOURS", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "sleep 60");
        ChainStep b = f.step("B", "exit 1");
        Run runA = f.run(a, RunStatus.RUNNING, 1, null);
        Run runB = f.run(b, RunStatus.DONE_KO, 1, 1);

        mockMvc.perform(post("/api/v1/productions/{id}/resume", f.production.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isNotEmpty());

        assertThat(runRepository.findById(runA.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.RUNNING);
    }

    @Test
    void repriseRefuseeSurProductionEnCours() throws Exception {
        // run DONE_KO, aucun RUNNING, mais la production n'est pas encore close par le moteur :
        // la reprise entrerait en course avec sa fin de production (reconcile RUNNING -> DONE_KO)
        Fixture f = new Fixture("RESUME-PRODENCOURS", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "exit 1");
        ChainStep b = f.step("B", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        Run runA = f.run(a, RunStatus.DONE_KO, 1, 1);
        Run runB = f.run(b, RunStatus.SKIPPED, 0, null);

        mockMvc.perform(post("/api/v1/productions/{id}/resume", f.production.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isNotEmpty());

        Run apresA = runRepository.findById(runA.getId()).orElseThrow();
        assertThat(apresA.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apresA.getAttempt()).isEqualTo(1);
        assertThat(apresA.getExitCode()).isEqualTo(1);
        assertThat(runRepository.findById(runB.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.SKIPPED);
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.RUNNING);
    }

    @Test
    void repriseRefuseeSiRienNaEchoue() throws Exception {
        Fixture f = new Fixture("RESUME-RIEN", ProductionStatus.DONE_OK);
        ChainStep a = f.step("A", "true");
        f.run(a, RunStatus.DONE_OK, 1, 0);

        mockMvc.perform(post("/api/productions/{id}/resume", f.production.getId()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isNotEmpty());
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void doubleRepriseSimultanee() throws Exception {
        // B attend H (HELD) : après la première reprise, la production reste RUNNING avec B en WAITING,
        // le second clic ne doit rien trouver à reprendre
        Fixture f = new Fixture("RESUME-DOUBLE", ProductionStatus.DONE_KO);
        ChainStep a = f.step("A", "true");
        ChainStep h = f.step("H", "true");
        ChainStep b = f.step("B", "exit 1");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.dep(b, h, DependencyCondition.ON_SUCCESS);
        f.run(a, RunStatus.DONE_OK, 1, 0);
        f.run(h, RunStatus.HELD, 0, null);
        Run runB = f.run(b, RunStatus.DONE_KO, 2, 1);
        Long prodId = f.production.getId();

        CountDownLatch depart = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> appels = List.of(
                    pool.submit(() -> reprendre(depart, prodId)),
                    pool.submit(() -> reprendre(depart, prodId)));
            depart.countDown();
            List<Integer> codes = List.of(appels.get(0).get(30, TimeUnit.SECONDS), appels.get(1).get(30, TimeUnit.SECONDS));
            assertThat(codes).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }

        List<Run> runs = runRepository.findByProductionId(prodId);
        assertThat(runs).as("aucun run dupliqué").hasSize(3);
        Run apresB = runRepository.findById(runB.getId()).orElseThrow();
        assertThat(apresB.getStatus()).isEqualTo(RunStatus.WAITING);
        assertThat(apresB.getAttempt()).isZero();
        assertThat(productionRepository.findById(prodId).orElseThrow().getStatus()).isEqualTo(ProductionStatus.RUNNING);
        assertThat(auditRepository.findAll().stream()
                .filter(l -> "RESUME_PRODUCTION".equals(l.getAction()))
                .filter(l -> ("production " + prodId).equals(l.getTarget())))
                .as("une seule reprise tracée").hasSize(1);
    }

    private int reprendre(CountDownLatch depart, Long prodId) throws InterruptedException {
        depart.await();
        try {
            operatorService.resumeProduction(prodId, "double-clic");
            return 200;
        } catch (ConflictException e) {
            return 409;
        }
    }

    /** Jeu de données : une application, une chaîne et sa production, des étapes SHELL. */
    private class Fixture {
        final Application app;
        final Chain chain;
        final Production production;
        int ordre = 0;

        Fixture(String code, ProductionStatus statut) {
            Application a = new Application();
            a.setCode(code);
            a.setName(code);
            app = applicationRepository.save(a);
            Chain c = new Chain();
            c.setApplication(app);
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
