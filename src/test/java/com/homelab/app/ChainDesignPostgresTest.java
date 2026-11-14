package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ChainDesignService;
import com.homelab.app.scheduler.ChainSnapshotService;
import com.homelab.app.scheduler.TriggerScheduler;
import org.springframework.transaction.support.TransactionTemplate;
import com.homelab.app.web.DesignDto.AlertRuleDesign;
import com.homelab.app.web.DesignDto.DependencyDesign;
import com.homelab.app.web.DesignDto.TriggerDesign;
import com.homelab.app.web.DesignDto.VariableDesign;
import com.homelab.app.web.TriggerController.TriggerRequest;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.DesignResult;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepDesign;
import com.homelab.app.web.DesignDto.StepRef;
import com.homelab.app.web.DesignValidationException;
import com.homelab.app.web.JobController.JobRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Sur un vrai PostgreSQL (READ COMMITTED) : deux publications simultanées de la même version, une seule
 * passe (le CAS en attente du verrou de ligne réévalue sa condition après le commit) ; application d'une
 * conception (création, retrait, suppression, liens) ; une création ou relance de production attend la
 * publication en cours ; instantané {@code chain_version} et audit détaillé, ou ni l'un ni l'autre en cas d'échec.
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
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired ChainSnapshotService snapshotService;
    @Autowired ObjectMapper json;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired TransactionTemplate transactions;
    @Autowired VariableRepository variableRepository;
    @Autowired AlertRuleRepository alertRuleRepository;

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
    void laPublicationVerrouilleLesJobsModifiesParIdCroissant() throws Exception {
        scenario.jobsModifiesVerrouillesParIdCroissant("DL-PG-ORDRE-JOBS");
    }

    @Test
    void suppressionDUnDeclencheurDeplaceConcurremmentEstRefusee() throws Exception {
        scenario.suppressionDeclencheurDeplaceRefusee("DL-PG-DEPLACE");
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
                null, null, null, null, null);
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

    @Test
    void publicationEnregistreInstantaneEtAudit() throws Exception {
        Application app = new Application();
        app.setCode("DS-PG");
        app.setName("DS-PG");
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("appel");
        job.setType(JobType.SHELL);
        job.setTaskPayload("curl -H 'Authorization: Bearer SECRET000'");
        job.setTimeoutSeconds(60);
        Job sauve = jobRepository.save(job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("pg-inst");
        chain = chainRepository.save(chain);
        ChainStep a = etape(chain, sauve, "A");
        Long chainId = chain.getId();
        Long jobId = sauve.getId();

        // échec (cycle) : ni instantané ni audit
        assertThatThrownBy(() -> designService.publish(chainId, new DesignRequest(0L, "raté", List.of(
                        new StepDesign("a", a.getId(), "A", new JobDesign(jobId, null, null, null)),
                        new StepDesign("b", null, "B", new JobDesign(jobId, null, null, null))),
                List.of(new DependencyDesign("a", "b", null), new DependencyDesign("b", "a", null))), "alice"))
                .isInstanceOf(DesignValidationException.class);
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chainId)).isEmpty();
        assertThat(audits(chainId)).isEmpty();

        // succès : payload et timeout modifiés, étape B et lien ajoutés
        JobRequest champs = new JobRequest(app.getId(), "appel", null, JobType.SHELL,
                "curl -H 'Authorization: Bearer SECRET123'", 120, null, null, null, null);
        designService.publish(chainId, new DesignRequest(0L, "première version", List.of(
                        new StepDesign("a", a.getId(), "A", new JobDesign(jobId, champs, null, null)),
                        new StepDesign("b", null, "B", new JobDesign(jobId, null, null, null))),
                List.of(new DependencyDesign("a", "b", DependencyCondition.ON_FAILURE))), "alice");

        List<ChainVersion> versions = versionRepository.findByChainIdOrderByNumeroDesc(chainId);
        assertThat(versions).hasSize(1);
        assertThat(versions.get(0).getNumero()).isEqualTo(1L);
        assertThat(versions.get(0).getComment()).isEqualTo("première version");
        assertThat(versions.get(0).getWho()).isEqualTo("alice");
        assertThat(versions.get(0).getStatus()).isEqualTo("PUBLISHED");
        assertThat(snapshotService.snapshot(chainId)).isEqualTo(versions.get(0).getSnapshot());
        assertThat(json.readTree(versions.get(0).getSnapshot()).get("steps")).hasSize(2);

        List<AuditLog> logs = audits(chainId);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getAction()).isEqualTo("PUBLISH_CHAIN_DESIGN");
        assertThat(logs.get(0).getDetails()).doesNotContain("SECRET123").doesNotContain("SECRET000");
        JsonNode details = json.readTree(logs.get(0).getDetails());
        assertThat(details.get("versionAvant").asLong()).isZero();
        assertThat(details.get("versionApres").asLong()).isEqualTo(1L);
        assertThat(details.get("changes")).extracting(JsonNode::asText).containsExactly(
                "job modifié : appel (taskPayload modifié, timeoutSeconds 60 → 120)",
                "étape ajoutée : B",
                "lien ajouté : A → B (ON_FAILURE)");
    }

    @Test
    void sectionsPublieesSurPostgres() throws Exception {
        Application app = new Application();
        app.setCode("DSEC-PG");
        app.setName("DSEC-PG");
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("j");
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("pg-sections");
        chain = chainRepository.save(chain);
        ChainStep a = etape(chain, job, "A");
        Long chainId = chain.getId();
        JobTrigger ancien = new JobTrigger();
        ancien.setTargetId(chainId);
        ancien.setScheduleType(ScheduleType.CYCLIC);
        ancien.setCycleSeconds(60);
        Instant dernier = Instant.parse("2026-11-01T10:00:00Z");
        ancien.setLastFiredAt(dernier);
        ancien = triggerRepository.save(ancien);
        Variable secret = new Variable();
        secret.setScope(VariableScope.CHAIN);
        secret.setScopeId(chainId);
        secret.setName("TOKEN");
        secret.setValue("PG-SECRET-1");
        secret.setSecret(true);
        secret = variableRepository.save(secret);

        // sections seules (ni étapes ni liens) : déclencheur modifié + créé, secret gardé, variable et règle créées
        TriggerRequest cycle = new TriggerRequest(chainId, null, null, ScheduleType.CYCLIC, null, 120,
                null, null, null, null);
        TriggerRequest cron = new TriggerRequest(chainId, null, 0, ScheduleType.CRON, "0 0 2 * * *", null,
                null, null, CatchUpPolicy.LATEST, true);
        DesignResult resultat = designService.publish(chainId, new DesignRequest(0L, "sections", null, null,
                List.of(new TriggerDesign(ancien.getId(), cycle), new TriggerDesign(null, cron)),
                List.of(new VariableDesign(secret.getId(), "TOKEN", null, true),
                        new VariableDesign(null, "REGION", "eu", false)),
                new AlertRuleDesign(true, false, null, "https://hooks.exemple/PG-HOOK")), "alice");

        assertThat(resultat.version()).isEqualTo(1L);
        assertThat(resultat.steps()).isEmpty();
        assertThat(resultat.triggerIds()).hasSize(2).first().isEqualTo(ancien.getId());
        assertThat(resultat.variableIds()).hasSize(2).first().isEqualTo(secret.getId());
        JobTrigger relu = triggerRepository.findById(ancien.getId()).orElseThrow();
        assertThat(relu.getCycleSeconds()).isEqualTo(120);
        assertThat(relu.getLastFiredAt()).isEqualTo(dernier);
        assertThat(variableRepository.findById(secret.getId()).orElseThrow().getValue()).isEqualTo("PG-SECRET-1");
        assertThat(alertRuleRepository.findById(chainId).orElseThrow().isOnFailure()).isTrue();
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chainId))
                .extracting(ChainStep::getId).containsExactly(a.getId());

        String instantane = versionRepository.findByChainIdOrderByNumeroDesc(chainId).get(0).getSnapshot();
        assertThat(instantane).doesNotContain("PG-SECRET-1").doesNotContain("PG-HOOK");
        assertThat(snapshotService.snapshot(chainId)).isEqualTo(instantane);
        JsonNode inst = json.readTree(instantane);
        assertThat(inst.get("triggers")).hasSize(2);
        assertThat(inst.get("variables")).extracting(n -> n.get("name").asText()).containsExactly("REGION", "TOKEN");
        assertThat(inst.at("/alertRule/webhookConfigured").asBoolean()).isTrue();
        String details = audits(chainId).get(0).getDetails();
        assertThat(details).doesNotContain("PG-SECRET-1").doesNotContain("PG-HOOK");
        assertThat(json.readTree(details).get("changes")).extracting(JsonNode::asText).containsExactly(
                "déclencheur modifié : #" + ancien.getId() + " (cycleSeconds 60 → 120)",
                "déclencheur ajouté : CRON « 0 0 2 * * * »",
                "variable ajoutée : REGION",
                "règle d'alerte : onFailure false → true, webhookUrl modifiée");

        // section vide : tout supprimé (déclencheurs sans clé étrangère bloquante)
        designService.publish(chainId, new DesignRequest(1L, null, null, null, List.of(), List.of(), null), "alice");
        assertThat(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chainId)).isEmpty();
        assertThat(variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chainId)).isEmpty();
        assertThat(alertRuleRepository.findById(chainId)).isPresent();
    }

    /**
     * Un tick qui a lu le déclencheur avant la publication puis attend le verrou de la chaîne (pour créer sa
     * production) ne doit pas réécrire, après le commit de la publication, les anciens champs de
     * planification : il ne marque que {@code last_fired_at}.
     */
    @Test
    void unTickConcurrentNEcrasePasLeDeclencheurPublie() throws Exception {
        Application app = new Application();
        app.setCode("DSEC-PG-TICK");
        app.setName("DSEC-PG-TICK");
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("j");
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job = jobRepository.save(job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("pg-tick");
        chain = chainRepository.save(chain);
        etape(chain, job, "A");
        Long chainId = chain.getId();
        JobTrigger t = new JobTrigger();
        t.setTargetId(chainId);
        t.setScheduleType(ScheduleType.CYCLIC);
        t.setCycleSeconds(60);
        t.setCatchUpPolicy(CatchUpPolicy.ALL);
        Instant avant = Instant.now().minusSeconds(300);
        t.setLastFiredAt(avant);
        JobTrigger trigger = triggerRepository.save(t);

        TriggerRequest nouveau = new TriggerRequest(chainId, null, null, ScheduleType.CYCLIC, null, 120,
                null, null, null, null);
        DesignRequest req = new DesignRequest(0L, null, null, null,
                List.of(new TriggerDesign(trigger.getId(), nouveau)), null, null);
        CountDownLatch publiee = new CountDownLatch(1);
        CountDownLatch liberer = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> publication = pool.submit(() -> transactions.executeWithoutResult(tx -> {
                designService.publish(chainId, req, "alice");
                publiee.countDown();
                try {
                    liberer.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(publiee.await(10, TimeUnit.SECONDS)).isTrue();

            // le tick lit l'ancien déclencheur (lecture non bloquée) puis attend la chaîne
            Future<?> tick = pool.submit(() -> triggerScheduler.computeProductions(Instant.now()));
            assertThatThrownBy(() -> tick.get(600, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            liberer.countDown();
            publication.get(10, TimeUnit.SECONDS);
            tick.get(10, TimeUnit.SECONDS);
        } finally {
            liberer.countDown();
            pool.shutdownNow();
        }

        JobTrigger relu = triggerRepository.findById(trigger.getId()).orElseThrow();
        assertThat(relu.getCycleSeconds()).as("le cycle publié survit au tick").isEqualTo(120);
        assertThat(relu.getLastFiredAt()).isAfter(avant);
        assertThat(productionRepository.findByChainIdAndStatusIn(chainId, List.of(ProductionStatus.values())))
                .isNotEmpty();
    }

    private List<AuditLog> audits(Long chainId) {
        return auditLogRepository.findAll().stream()
                .filter(l -> ("chain " + chainId).equals(l.getTarget()))
                .toList();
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
