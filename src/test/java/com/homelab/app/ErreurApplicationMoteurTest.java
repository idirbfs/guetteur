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
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** Erreur d'application : propagation par job (propagerErreur) et job ERREUR_APPLICATION évalué par le moteur. */
@SpringBootTest
class ErreurApplicationMoteurTest {

    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void unEchecQuiNePropagePasLaisseLaProductionOk() {
        Scene s = scene("EA-NP");
        ChainStep a = etape(s, job(s, "a", JobType.SHELL, "true", false), "A");
        run(s, a, RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statutProd(s)).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void unEchecQuiPropageMetLaProductionEnErreur() {
        Scene s = scene("EA-P");
        ChainStep a = etape(s, job(s, "a", JobType.SHELL, "true", true), "A");
        run(s, a, RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statutProd(s)).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void unAbortedMetToujoursLaProductionEnErreur() {
        Scene s = scene("EA-AB");
        ChainStep a = etape(s, job(s, "a", JobType.SHELL, "true", false), "A");
        run(s, a, RunStatus.ABORTED);
        runScheduler.advance();
        assertThat(statutProd(s)).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void laBrancheSiEchecPartMemeSiLEchecNePropagePas() {
        Scene s = scene("EA-BR");
        ChainStep a = etape(s, job(s, "a", JobType.SHELL, "true", false), "A");
        Job erreur = job(s, "e", JobType.ERREUR_APPLICATION, "{\"message\":\"Rapport {{CHAINE}} KO\"}", true);
        ChainStep e = etape(s, erreur, "E");
        dependance(e, a, DependencyCondition.ON_FAILURE);
        run(s, a, RunStatus.DONE_KO);
        Run re = run(s, e, RunStatus.WAITING);
        runScheduler.advance();
        assertThat(statut(re)).as("le run ERREUR_APPLICATION est DONE_OK").isEqualTo(RunStatus.DONE_OK);
        Production p = productionRepository.findById(s.prod.getId()).orElseThrow();
        assertThat(p.isEnErreur()).isTrue();
        assertThat(p.getMessageErreur()).isEqualTo("Rapport chaine-EA-BR KO");
        assertThat(p.getStatus()).as("production en erreur malgré des runs tous OK ou non propagés")
                .isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void erreurApplicationNonDeclencheeEstSautee() {
        Scene s = scene("EA-SK");
        ChainStep a = etape(s, job(s, "a", JobType.SHELL, "true", true), "A");
        ChainStep e = etape(s, job(s, "e", JobType.ERREUR_APPLICATION, "{\"message\":\"x\"}", true), "E");
        dependance(e, a, DependencyCondition.ON_FAILURE);
        run(s, a, RunStatus.DONE_OK);
        Run re = run(s, e, RunStatus.WAITING);
        runScheduler.advance();
        assertThat(statut(re)).isEqualTo(RunStatus.SKIPPED);
        Production p = productionRepository.findById(s.prod.getId()).orElseThrow();
        assertThat(p.isEnErreur()).isFalse();
        assertThat(p.getStatus()).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void erreurApplicationAttendSesPrerequis() {
        Scene s = scene("EA-WT");
        ChainStep a = etape(s, job(s, "a", JobType.SHELL, "true", true), "A");
        ChainStep e = etape(s, job(s, "e", JobType.ERREUR_APPLICATION, "{\"message\":\"x\"}", true), "E");
        dependance(e, a, DependencyCondition.ALWAYS);
        run(s, a, RunStatus.RUNNING);
        Run re = run(s, e, RunStatus.WAITING);
        runScheduler.advance();
        assertThat(statut(re)).isEqualTo(RunStatus.WAITING);
    }

    @Test
    void payloadIllisibleOuVariableInconnueEchoueLeRun() {
        Scene s = scene("EA-BAD");
        ChainStep e1 = etape(s, job(s, "e1", JobType.ERREUR_APPLICATION, "pas du json", true), "E1");
        ChainStep e2 = etape(s, job(s, "e2", JobType.ERREUR_APPLICATION, "{\"message\":\"{{INCONNUE}}\"}", true), "E2");
        Run r1 = run(s, e1, RunStatus.WAITING);
        Run r2 = run(s, e2, RunStatus.WAITING);
        runScheduler.advance();
        assertThat(statut(r1)).isEqualTo(RunStatus.DONE_KO);
        assertThat(statut(r2)).isEqualTo(RunStatus.DONE_KO);
    }

    // ---- fabrique ----

    private record Scene(Application app, Chain chain, Production prod) {
    }

    private Scene scene(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        return new Scene(app, chain, prod);
    }

    private Job job(Scene s, String nom, JobType type, String payload, boolean propage) {
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, s.app));
        j.setName(nom);
        j.setType(type);
        j.setTaskPayload(payload);
        j.setPropagerErreur(propage);
        return jobRepository.save(j);
    }

    private final java.util.Map<Long, Job> jobsParEtape = new java.util.HashMap<>();

    private ChainStep etape(Scene s, Job job, String nom) {
        ChainStep st = new ChainStep();
        st.setChain(s.chain);
        st.setJob(job);
        st.setName(nom);
        st = chainStepRepository.save(st);
        jobsParEtape.put(st.getId(), job);
        return st;
    }

    private void dependance(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(condition);
        dependencyRepository.save(d);
    }

    private Run run(Scene s, ChainStep step, RunStatus statut) {
        Run r = new Run();
        r.setProduction(s.prod);
        r.setJob(jobsParEtape.get(step.getId()));
        r.setChainStep(step);
        r.setStatus(statut);
        r.setAttempt(0);
        return runRepository.save(r);
    }

    private RunStatus statut(Run run) {
        return runRepository.findById(run.getId()).orElseThrow().getStatus();
    }

    private ProductionStatus statutProd(Scene s) {
        return productionRepository.findById(s.prod.getId()).orElseThrow().getStatus();
    }
}
