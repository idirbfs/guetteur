package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Une étape retirée (conservée pour l'historique) est ignorée par le moteur dans les nouvelles
 * productions, mais son run est toujours attendu dans les productions qui en ont un.
 */
@SpringBootTest
class RetiredStepEngineTest {

    @Autowired RunScheduler runScheduler;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired JobTriggerRepository triggerRepository;

    @Test
    void nouvelleProductionNeCopiePasLEtapeRetiree() {
        Fixture f = chaine("RET-COPIE");
        JobTrigger trigger = new JobTrigger();
        trigger.setTargetType(TargetType.CHAIN);
        trigger.setTargetId(f.chain.getId());
        trigger.setScheduleType(ScheduleType.MANUAL);
        trigger.setProductionDateOffset(0);
        trigger = triggerRepository.save(trigger);

        Production prod = triggerScheduler.fireNow(trigger, Instant.now());

        List<String> noms = runRepository.findByProductionId(prod.getId()).stream()
                .map(r -> r.getChainStep().getName()).sorted().toList();
        assertThat(noms).containsExactly("A", "C");
    }

    @Test
    void dependanceVersEtapeRetireeNeBloquePas() {
        Fixture f = chaine("RET-DEP");
        Production prod = production(f.chain, LocalDate.now());
        run(prod, f.job, f.a, RunStatus.DONE_OK);
        Run c = run(prod, f.job, f.c, RunStatus.WAITING);

        runScheduler.advance();
        runScheduler.advance();

        assertThat(runRepository.findById(c.getId()).orElseThrow().getStatus())
                .as("B est retirée : C ne doit pas attendre indéfiniment")
                .isNotEqualTo(RunStatus.WAITING);
    }

    @Test
    void ancienneProductionAttendLeRunDeLEtapeRetiree() {
        // ancienne production A -> B -> C dont B a été retirée depuis (lien B -> C conservé) :
        // B a un run dans cette production, C doit l'attendre (relance, reprise, forçage)
        Fixture f = chaine("RET-ATTENTE");
        Production prod = production(f.chain, LocalDate.now().minusDays(3));
        Run b = run(prod, f.job, f.b, RunStatus.WAITING);
        Run c = run(prod, f.job, f.c, RunStatus.WAITING);

        runScheduler.advance();

        assertThat(runRepository.findById(b.getId()).orElseThrow().getStatus())
                .as("B attend A (absente de la production, non retirée)")
                .isEqualTo(RunStatus.WAITING);
        assertThat(runRepository.findById(c.getId()).orElseThrow().getStatus())
                .as("B est retirée mais a un run dans la production : C doit l'attendre")
                .isEqualTo(RunStatus.WAITING);
    }

    @Test
    void anciennesProductionsInchangees() {
        // ancienne production : l'échec du run de l'étape retirée B se propage encore à C (ON_SUCCESS),
        // comme avant le retrait ; ignorer B lancerait C
        Fixture f = chaine("RET-ANCIEN");
        Production prod = production(f.chain, LocalDate.now().minusDays(3));
        run(prod, f.job, f.a, RunStatus.DONE_OK);
        run(prod, f.job, f.b, RunStatus.DONE_KO);
        Run c = run(prod, f.job, f.c, RunStatus.WAITING);

        runScheduler.advance();

        assertThat(runRepository.findById(c.getId()).orElseThrow().getStatus())
                .as("B (retirée) a échoué dans cette production : C (ON_SUCCESS) est sautée, pas lancée")
                .isEqualTo(RunStatus.SKIPPED);
        List<String> noms = runRepository.findByProductionId(prod.getId()).stream()
                .map(r -> r.getChainStep().getName()).sorted().toList();
        assertThat(noms).containsExactly("A", "B", "C");
        assertThat(productionRepository.findById(prod.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.DONE_KO);
    }

    private record Fixture(Chain chain, Job job, ChainStep a, ChainStep b, ChainStep c) { }

    /** Construit A -> B -> C avec B retirée. */
    private Fixture chaine(String code) {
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

        ChainStep a = etape(chain, job, "A", 1);
        ChainStep b = etape(chain, job, "B", 2);
        ChainStep c = etape(chain, job, "C", 3);
        dependance(b, a);
        dependance(c, b);
        b.setRetired(true);
        b = chainStepRepository.save(b);
        return new Fixture(chain, job, a, b, c);
    }

    private Production production(Chain chain, LocalDate date) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(date);
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        return productionRepository.save(prod);
    }

    private ChainStep etape(Chain chain, Job job, String nom, int ordre) {
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        s.setOrderHint(ordre);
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
