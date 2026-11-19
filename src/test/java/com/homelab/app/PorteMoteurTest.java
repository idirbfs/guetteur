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

/** Une porte logique est évaluée par le moteur sans exécuteur : vraie = DONE_OK, fausse = SKIPPED. */
@SpringBootTest
class PorteMoteurTest {

    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void ouEstVraiSiUnPrerequisReussit() {
        Run porte = scenario("PORTE-OU", "OU", RunStatus.DONE_KO, RunStatus.DONE_OK);
        runScheduler.advance();
        assertThat(statut(porte)).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void etEstFausseSiUnPrerequisEchoue() {
        Run porte = scenario("PORTE-ET", "ET", RunStatus.DONE_OK, RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statut(porte)).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void xorExigeExactementUnSucces() {
        Run vrai = scenario("PORTE-XOR1", "XOR", RunStatus.DONE_OK, RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statut(vrai)).isEqualTo(RunStatus.DONE_OK);
        Run faux = scenario("PORTE-XOR2", "XOR", RunStatus.DONE_OK, RunStatus.DONE_OK);
        runScheduler.advance();
        assertThat(statut(faux)).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void xandToutOuRien() {
        Run vrai = scenario("PORTE-XAND1", "XAND", RunStatus.DONE_KO, RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statut(vrai)).isEqualTo(RunStatus.DONE_OK);
        Run faux = scenario("PORTE-XAND2", "XAND", RunStatus.DONE_OK, RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statut(faux)).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void attendQueTousLesPrerequisSoientTermines() {
        Run porte = scenario("PORTE-ATTEND", "OU", RunStatus.DONE_OK, RunStatus.RUNNING);
        runScheduler.advance();
        assertThat(statut(porte)).as("B tourne encore : la porte attend").isEqualTo(RunStatus.WAITING);
    }

    @Test
    void nonInverseSonEntree() {
        Run porte = non("PORTE-NON", RunStatus.DONE_KO);
        runScheduler.advance();
        assertThat(statut(porte)).isEqualTo(RunStatus.DONE_OK);
        Run faux = non("PORTE-NON2", RunStatus.DONE_OK);
        runScheduler.advance();
        assertThat(statut(faux)).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void porteMalFormeeEchoueSansExecuteur() {
        Run porte = scenarioAvecPayload("PORTE-KO", "pas du json", RunStatus.DONE_OK, RunStatus.DONE_OK);
        runScheduler.advance();
        assertThat(statut(porte)).isEqualTo(RunStatus.DONE_KO);
    }

    private RunStatus statut(Run run) {
        return runRepository.findById(run.getId()).orElseThrow().getStatus();
    }

    private Run scenario(String code, String operateur, RunStatus a, RunStatus b) {
        return scenarioAvecPayload(code, "{\"operateur\":\"" + operateur + "\"}", a, b);
    }

    /** A, B -> porte (conditions ON_SUCCESS) ; renvoie le run de la porte (WAITING). */
    private Run scenarioAvecPayload(String code, String payload, RunStatus statutA, RunStatus statutB) {
        Contexte c = contexte(code, payload);
        ChainStep a = etape(c.chain, c.job, "A");
        ChainStep b = etape(c.chain, c.job, "B");
        dependance(c.porte, a);
        dependance(c.porte, b);
        run(c.prod, c.job, a, statutA);
        run(c.prod, c.job, b, statutB);
        return run(c.prod, c.porteJob, c.porte, RunStatus.WAITING);
    }

    private Run non(String code, RunStatus statutA) {
        Contexte c = contexte(code, "{\"operateur\":\"NON\"}");
        ChainStep a = etape(c.chain, c.job, "A");
        dependance(c.porte, a);
        run(c.prod, c.job, a, statutA);
        return run(c.prod, c.porteJob, c.porte, RunStatus.WAITING);
    }

    private record Contexte(Chain chain, Job job, Job porteJob, ChainStep porte, Production prod) {
    }

    private Contexte contexte(String code, String payload) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        Job porteJob = new Job();
        porteJob.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        porteJob.setName("porte-" + code);
        porteJob.setType(JobType.GATE);
        porteJob.setTaskPayload(payload);
        porteJob = jobRepository.save(porteJob);
        ChainStep porte = etape(chain, porteJob, "PORTE");
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        return new Contexte(chain, job, porteJob, porte, prod);
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        return chainStepRepository.save(s);
    }

    private void dependance(ChainStep step, ChainStep prerequis) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(DependencyCondition.ON_SUCCESS);
        dependencyRepository.save(d);
    }

    private Run run(Production prod, Job job, ChainStep step, RunStatus statut) {
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(job);
        r.setChainStep(step);
        r.setStatus(statut);
        r.setAttempt(0);
        return runRepository.save(r);
    }
}
