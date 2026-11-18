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
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.EvenementTempsReel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** « Modifier le statut » d'un run : écriture directe (DONE_OK, DONE_KO, RUNNING, WAITING), quel que soit l'état de départ. */
@AutoConfigureMockMvc
class StatutRunDirectTest extends AbstractPostgresTest {

    private static final List<EvenementTempsReel> VUS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Capture {
        @Bean
        AbonneEvenements captureStatutDirect() {
            return VUS::add;
        }
    }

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

    @BeforeEach
    void vider() {
        VUS.clear();
    }

    private ResultActions statut(Run run, String valeur) throws Exception {
        return mockMvc.perform(post("/api/v1/runs/{id}/statut", run.getId()).header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON).content("{\"statut\":\"" + valeur + "\"}"));
    }

    private Run relire(Run run) {
        return runRepository.findById(run.getId()).orElseThrow();
    }

    @Test
    void waitingVersDoneOkDebloqueLAvalOnSuccess() throws Exception {
        Fixture f = new Fixture("STAT-WOK", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        ChainStep c = f.step("C", "true");
        f.dep(c, a, DependencyCondition.ON_SUCCESS);
        Run runA = f.run(a, RunStatus.WAITING, 0, null);
        Run runC = f.run(c, RunStatus.WAITING, 0, null);

        statut(runA, "DONE_OK").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));

        Run apres = relire(runA);
        assertThat(apres.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(apres.getEndedAt()).isNotNull();
        assertThat(apres.getStartedAt()).isNotNull();
        assertThat(apres.getFinEnregistreeLe()).as("cumuls de la page Runs").isNotNull();
        assertThat(apres.getNextAttemptAt()).isNull();
        assertThat(apres.getExitCode()).isZero();
        assertThat(apres.getDetails()).contains("Statut forcé à DONE_OK par alice");
        attendreRun(runC, RunStatus.DONE_OK);
    }

    @Test
    void runningVersDoneKoDeclencheOnFailureEtSauteOnSuccess() throws Exception {
        Fixture f = new Fixture("STAT-RKO", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "sleep 60");
        ChainStep ok = f.step("OK", "true");
        ChainStep ko = f.step("KO", "true");
        f.dep(ok, a, DependencyCondition.ON_SUCCESS);
        f.dep(ko, a, DependencyCondition.ON_FAILURE);
        Run runA = f.run(a, RunStatus.RUNNING, 1, null);
        Run runOk = f.run(ok, RunStatus.WAITING, 0, null);
        Run runKo = f.run(ko, RunStatus.WAITING, 0, null);

        statut(runA, "DONE_KO").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_KO"));

        Run apres = relire(runA);
        assertThat(apres.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apres.getExitCode()).isEqualTo(1);
        assertThat(apres.getEndedAt()).isNotNull();
        assertThat(apres.getFinEnregistreeLe()).isNotNull();
        attendreRun(runKo, RunStatus.DONE_OK);
        attendreRun(runOk, RunStatus.SKIPPED);
    }

    @Test
    void doneKoVersWaitingRelanceQuandLesPrerequisSontOkEtRouvreLaProduction() throws Exception {
        Fixture f = new Fixture("STAT-KOW", ProductionStatus.DONE_KO);
        ChainStep p = f.step("P", "true");
        ChainStep a = f.step("A", "true");
        f.dep(a, p, DependencyCondition.ON_SUCCESS);
        f.run(p, RunStatus.DONE_OK, 1, 0);
        Run runA = f.run(a, RunStatus.DONE_KO, 2, 1);
        runA.setDetails("échec précédent");
        runA = runRepository.save(runA);

        statut(runA, "WAITING").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("WAITING"))
                .andExpect(jsonPath("$.attempt").value(0))
                .andExpect(jsonPath("$.endedAt").doesNotExist())
                .andExpect(jsonPath("$.exitCode").doesNotExist());

        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .as("production terminée rouverte").isNotEqualTo(ProductionStatus.DONE_KO);
        Run avant = relire(runA);
        assertThat(avant.getFinEnregistreeLe()).isNull();
        assertThat(avant.getNextAttemptAt()).isNull();
        attendreRun(runA, RunStatus.DONE_OK);
        attendreProduction(f, ProductionStatus.DONE_OK);
    }

    @Test
    void waitingAttendSesSatisfactionsPuisSeLance() throws Exception {
        Fixture f = new Fixture("STAT-WATT", ProductionStatus.RUNNING);
        ChainStep p = f.step("P", "true");
        ChainStep a = f.step("A", "true");
        f.dep(a, p, DependencyCondition.ON_SUCCESS);
        Run runP = f.run(p, RunStatus.RUNNING, 1, null); // sans process : seul le test le termine
        Run runA = f.run(a, RunStatus.DONE_OK, 1, 0);

        statut(runA, "WAITING").andExpect(status().isOk());
        runScheduler.advance();
        assertThat(relire(runA).getStatus()).as("prérequis non satisfait").isEqualTo(RunStatus.WAITING);

        statut(runP, "DONE_OK").andExpect(status().isOk());
        attendreRun(runA, RunStatus.DONE_OK);
    }

    @Test
    void doneOkVersRunningRouvreLaProductionSansRienLancer() throws Exception {
        Fixture f = new Fixture("STAT-OKR", ProductionStatus.DONE_OK);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.DONE_OK, 1, 0);
        Instant ancienDebut = relire(runA).getStartedAt();

        statut(runA, "RUNNING").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RUNNING"));
        runScheduler.advance();

        Run apres = relire(runA);
        assertThat(apres.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(apres.getAttempt()).isEqualTo(2);
        assertThat(apres.getEndedAt()).isNull();
        assertThat(apres.getFinEnregistreeLe()).isNull();
        assertThat(apres.getStartedAt()).isAfter(ancienDebut);
        assertThat(apres.getLancementId()).as("aucune exécution lancée").isNull();
        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.RUNNING);
    }

    @Test
    void pendingVersRunningPasseLaProductionPendingEnCours() throws Exception {
        Fixture f = new Fixture("STAT-PR", ProductionStatus.PENDING);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.WAITING, 0, null);

        statut(runA, "RUNNING").andExpect(status().isOk());

        assertThat(productionRepository.findById(f.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.RUNNING);
        assertThat(relire(runA).getAttempt()).isEqualTo(1);
    }

    @Test
    void memeStatutSansEffetNiAudit() throws Exception {
        Fixture f = new Fixture("STAT-MEME", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.DONE_OK, 1, 0);

        statut(runA, "DONE_OK").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("DONE_OK"));

        assertThat(relire(runA).getDetails()).isNull();
        assertThat(auditRepository.findAll()).noneSatisfy(l ->
                assertThat(l.getTarget()).isEqualTo("run " + runA.getId()));
    }

    @Test
    void auditEtTempsReel() throws Exception {
        Fixture f = new Fixture("STAT-AUD", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.HELD, 0, null);

        statut(runA, "DONE_OK").andExpect(status().isOk());

        assertThat(auditRepository.findAll()).anySatisfy(l -> {
            assertThat(l.getAction()).isEqualTo("RUN_STATUS_SET");
            assertThat(l.getTarget()).isEqualTo("run " + runA.getId());
            assertThat(l.getWho()).isEqualTo("alice");
            assertThat(l.getDetails()).contains("HELD").contains("DONE_OK");
        });
        long limite = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < limite && !(vu(EvenementTempsReel.Type.RUN_UPDATED, runA.getId())
                && vu(EvenementTempsReel.Type.PRODUCTION_UPDATED, null))) {
            Thread.sleep(100);
        }
        assertThat(vu(EvenementTempsReel.Type.RUN_UPDATED, runA.getId())).isTrue();
        assertThat(vu(EvenementTempsReel.Type.PRODUCTION_UPDATED, null)).isTrue();
    }

    private boolean vu(EvenementTempsReel.Type type, Long runId) {
        return VUS.stream().anyMatch(e -> e.type() == type && (runId == null || runId.equals(e.runId())));
    }

    @Test
    void valeurInconnueRefusee() throws Exception {
        Fixture f = new Fixture("STAT-400", ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.WAITING, 0, null);

        for (String mauvaise : new String[] {"PENDING", "ABORTED", "SKIPPED", "HELD", "nimporte", ""}) {
            statut(runA, mauvaise).andExpect(status().isBadRequest());
        }
        mockMvc.perform(post("/api/runs/{id}/statut", runA.getId()).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        assertThat(relire(runA).getStatus()).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void runInconnu404() throws Exception {
        mockMvc.perform(post("/api/runs/{id}/statut", 987654321L).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"statut\":\"DONE_OK\"}"))
                .andExpect(status().isNotFound());
    }

    private void attendreRun(Run run, RunStatus attendu) throws InterruptedException {
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite && relire(run).getStatus() != attendu) {
            Thread.sleep(200);
            runScheduler.advance();
        }
        assertThat(relire(run).getStatus()).isEqualTo(attendu);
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
            job.setApplication(app);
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
