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
import com.homelab.app.scheduler.ChainDesignService;
import com.homelab.app.web.DesignDto.DependencyDesign;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.DesignResult;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepDesign;
import com.homelab.app.web.DesignDto.StepRef;
import com.homelab.app.web.JobController.JobRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sur un vrai PostgreSQL (READ COMMITTED) : deux publications simultanées de la même version, une seule
 * passe (le CAS en attente du verrou de ligne réévalue sa condition après le commit) ; application d'une
 * conception (création, retrait, suppression, liens) ; une création ou relance de production attend la
 * publication en cours.
 */
@AutoConfigureMockMvc
@Import(ChainDesignLockTest.Scenario.class)
class ChainDesignPostgresTest extends AbstractPostgresTest {

    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired ChainDesignService designService;
    @Autowired ChainDesignLockTest.Scenario scenario;

    @Test
    void doublePublicationSimultanee() throws Exception {
        ChainDesignGuardTest.verifierDoublePublication(mvc, applicationRepository, chainRepository, "DG-PG-DOUBLE");
    }

    @Test
    void creationDeProductionAttendLaPublication() throws Exception {
        scenario.creationAttendLaPublication("DL-PG-CREATION");
    }

    @Test
    void relanceDeProductionAttendLaPublication() throws Exception {
        scenario.relanceAttendLaPublication("DL-PG-RELANCE");
    }

    @Test
    void lesEcransHeritesPrennentLeVerrouDeLaChaineEnPremier() throws Exception {
        scenario.ecransHeritesVerrouillentLaChaineEnPremier("DL-PG-ECRANS");
    }

    @Test
    void publicationCreeRetireSupprimeEtRelie() {
        Application app = new Application();
        app.setCode("DA-PG");
        app.setName("DA-PG");
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("j");
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("pg");
        chain = chainRepository.save(chain);
        ChainStep executee = etape(chain, job, "EXECUTEE");
        ChainStep jamais = etape(chain, job, "JAMAIS");
        ChainStep gardee = etape(chain, job, "GARDEE");
        lien(jamais, executee);
        lien(gardee, executee);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now().minusDays(3));
        prod.setStatus(ProductionStatus.DONE_OK);
        prod = productionRepository.save(prod);
        Run run = new Run();
        run.setProduction(prod);
        run.setChainStep(executee);
        run.setJob(job);
        run.setStatus(RunStatus.DONE_OK);
        run.setAttempt(1);
        runRepository.save(run);

        // GARDEE conservée, EXECUTEE (a des runs) retirée puis son nom réutilisé, JAMAIS (sans run) supprimée
        JobRequest champs = new JobRequest(app.getId(), "j-neuf", null, JobType.SHELL, "echo neuf",
                null, null, null, null);
        DesignResult resultat = designService.publish(chain.getId(), new DesignRequest(0L, "pg", List.of(
                        new StepDesign("g", gardee.getId(), "GARDEE", new JobDesign(job.getId(), null, null, null)),
                        new StepDesign("n", null, "EXECUTEE", new JobDesign(null, champs, null, null))),
                List.of(new DependencyDesign("g", "n", DependencyCondition.ALWAYS))), "test");

        Map<String, StepRef> parRef = resultat.steps().stream()
                .collect(Collectors.toMap(StepRef::ref, r -> r));
        assertThat(resultat.version()).isEqualTo(1L);
        assertThat(stepRepository.findById(executee.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(stepRepository.findById(jamais.getId())).isEmpty();
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()))
                .extracting(ChainStep::getId)
                .containsExactly(gardee.getId(), parRef.get("n").id());
        assertThat(jobRepository.findById(parRef.get("n").jobId()).orElseThrow().getName()).isEqualTo("j-neuf");
        // le lien vers l'étape retirée est conservé, celui de l'étape supprimée a disparu
        assertThat(dependencyRepository.findByStepChainId(chain.getId()).stream()
                .map(d -> d.getDependsOnStep().getId() + ">" + d.getStep().getId() + ":" + d.getCondition()))
                .containsExactlyInAnyOrder(
                        executee.getId() + ">" + gardee.getId() + ":ON_SUCCESS",
                        gardee.getId() + ">" + parRef.get("n").id() + ":ALWAYS");
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(1L);
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(nom);
        return stepRepository.save(step);
    }

    /** {@code step} dépend de {@code prerequis}. */
    private void lien(ChainStep step, ChainStep prerequis) {
        ChainDependency dep = new ChainDependency();
        dep.setStep(step);
        dep.setDependsOnStep(prerequis);
        dependencyRepository.save(dep);
    }
}
