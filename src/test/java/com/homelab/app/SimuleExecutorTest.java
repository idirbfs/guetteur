package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.Simulation;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.SimuleExecutor;
import com.homelab.app.web.RequeteInvalide;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Jobs SIMULE (#127) : payload, tirage reproductible, fin par poll sans thread, moteur réel de bout en bout. */
@SpringBootTest
@AutoConfigureMockMvc
class SimuleExecutorTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired RunScheduler runScheduler;
    @Autowired RunStateService runState;
    @Autowired VariableService variableService;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired MockMvc mockMvc;

    /** Horloge réglable à la main. */
    static final class Horloge extends Clock {
        volatile Instant maintenant = Instant.now();

        void avancerMs(long ms) {
            maintenant = maintenant.plusMillis(ms);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return maintenant; }
    }

    // ---- payload et tirage (purs) ----

    @Test
    void payloadVideDonneUnRunImmediatEtSansEchec() {
        Simulation.Parametres p = Simulation.lire(null);
        assertThat(Simulation.tirer(p, 42, 0)).isEqualTo(new Simulation.Tirage(0, false));
    }

    @Test
    void payloadInvalideEstRefuse() {
        for (String mauvais : new String[]{"pas du json", "[]", "{\"inconnu\":1}", "{\"dureeMs\":-1}",
                "{\"dureeMs\":1.5}", "{\"tauxEchec\":2}", "{\"tauxEchec\":\"x\"}", "{\"mode\":\"thread\"}",
                "{\"dureeMs\":86400000,\"jitterMs\":1}"}) {
            assertThatThrownBy(() -> Simulation.lire(mauvais)).as(mauvais).isInstanceOf(RequeteInvalide.class);
        }
        assertThat(Simulation.lire("{\"dureeMs\":1000,\"jitterMs\":200,\"tauxEchec\":0.5,\"mode\":\"poll\"}"))
                .isEqualTo(new Simulation.Parametres(1000, 200, 0.5, Simulation.Mode.POLL));
    }

    @Test
    void leTirageEstReproductibleBorneEtChangeAvecLaTentative() {
        Simulation.Parametres p = new Simulation.Parametres(1000, 200, 0.3, Simulation.Mode.POLL);
        int echecs = 0;
        boolean varie = false;
        for (long id = 1; id <= 2000; id++) {
            Simulation.Tirage t = Simulation.tirer(p, id, 0);
            assertThat(Simulation.tirer(p, id, 0)).isEqualTo(t);
            assertThat(t.dureeMs()).isBetween(800L, 1200L);
            echecs += t.echec() ? 1 : 0;
            varie |= !Simulation.tirer(p, id, 1).equals(t);
        }
        assertThat(echecs).as("taux d'échec proche de 30 %").isBetween(480, 720);
        assertThat(varie).as("un retry fait un nouveau tirage").isTrue();
    }

    // ---- exécuteur, horloge contrôlée ----

    @Test
    void leRunSeTermineQuandSaDureeEstEcouleeEtPasAvant() {
        Horloge horloge = new Horloge();
        SimuleExecutor executeur = executeur(horloge, new SchedulerProperties());
        Scene s = scene();
        Run run = run(s, etape(s, job(s, "{\"dureeMs\":5000}", 0), "A"), RunStatus.PENDING);

        executeur.dispatch(run);
        Run lance = relire(run);
        assertThat(lance.getStatus()).isEqualTo(RunStatus.RUNNING);

        horloge.maintenant = lance.getStartedAt().plusMillis(4999);
        assertThat(executeur.poll(lance)).isFalse();
        assertThat(relire(run).getStatus()).isEqualTo(RunStatus.RUNNING);

        horloge.avancerMs(1);
        assertThat(executeur.poll(lance)).isTrue();
        Run fini = relire(run);
        assertThat(fini.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(fini.getExitCode()).isZero();
        assertThat(fini.getDetails()).contains("Succès simulé");
    }

    @Test
    void unRunPlusLongQueSonDelaiEchoueEnCode124() {
        Horloge horloge = new Horloge();
        SimuleExecutor executeur = executeur(horloge, new SchedulerProperties());
        Scene s = scene();
        Job j = job(s, "{\"dureeMs\":60000}", 0);
        j.setTimeoutSeconds(10);
        j = jobRepository.save(j);
        Run run = run(s, etape(s, j, "A"), RunStatus.PENDING);
        executeur.dispatch(run);
        Run lance = relire(run);

        horloge.maintenant = lance.getStartedAt().plusSeconds(10);
        assertThat(executeur.poll(lance)).isTrue();
        Run fini = relire(run);
        assertThat(fini.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fini.getExitCode()).isEqualTo(124);
    }

    // ---- moteur réel ----

    @Test
    void uneChaineSimuleeVaAuBoutParLeMoteur() {
        Scene s = scene();
        ChainStep a = etape(s, job(s, "{\"dureeMs\":0}", 0), "A");
        ChainStep b = etape(s, job(s, "{\"dureeMs\":0}", 0), "B");
        ChainStep c = etape(s, job(s, "{\"dureeMs\":0}", 0), "C");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        dependance(c, b, DependencyCondition.ON_SUCCESS);
        Run ra = run(s, a, RunStatus.WAITING);
        Run rb = run(s, b, RunStatus.WAITING);
        Run rc = run(s, c, RunStatus.WAITING);

        for (int i = 0; i < 10 && statutProd(s) == ProductionStatus.RUNNING; i++) {
            runScheduler.advance();
        }

        assertThat(relire(ra).getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(relire(rb).getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(relire(rc).getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(statutProd(s)).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void unEchecSimuleEpuiseSesRetriesPuisPropage() {
        Scene s = scene();
        Job j = job(s, "{\"tauxEchec\":1}", 2);
        j.setRetryDelaySeconds(0);
        j = jobRepository.save(j);
        ChainStep a = etape(s, j, "A");
        ChainStep b = etape(s, job(s, "{}", 0), "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        Run ra = run(s, a, RunStatus.WAITING);
        Run rb = run(s, b, RunStatus.WAITING);

        for (int i = 0; i < 20 && statutProd(s) == ProductionStatus.RUNNING; i++) {
            runScheduler.advance();
        }

        Run fini = relire(ra);
        assertThat(fini.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fini.getExitCode()).isEqualTo(1);
        assertThat(fini.getAttempt()).as("trois tentatives : la première et deux retries").isEqualTo(3);
        assertThat(relire(rb).getStatus()).isEqualTo(RunStatus.SKIPPED);
        assertThat(statutProd(s)).isEqualTo(ProductionStatus.DONE_KO);
    }

    // ---- API ----

    @Test
    void lApiValideLePayloadDUnJobSimule() throws Exception {
        long chainId = chaineParApi();
        mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("chainId", chainId, "name", "sim-ok", "type", "SIMULE",
                                "taskPayload", "{\"dureeMs\":1000,\"tauxEchec\":0.1}"))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/jobs").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("chainId", chainId, "name", "sim-ko", "type", "SIMULE",
                                "taskPayload", "{\"tauxEchec\":3}"))))
                .andExpect(status().isBadRequest());
    }

    // ---- fabrique ----

    private SimuleExecutor executeur(Horloge horloge, SchedulerProperties props) {
        return new SimuleExecutor(runState, variableService, props, new ClockService(horloge, props));
    }

    long chaineParApi() throws Exception {
        int n = SEQ.incrementAndGet();
        long envId = id(mockMvc.perform(post("/api/v1/environments").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("code", "SIMAPI" + n, "name", "Simulation " + n))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        return id(mockMvc.perform(post("/api/v1/chains").contentType("application/json")
                        .content(JSON.writeValueAsString(Map.of("environmentId", envId, "name", "chaine-sim-" + n))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private static long id(String corps) throws Exception {
        return JSON.readTree(corps).get("id").asLong();
    }

    private record Scene(Environment env, Chain chain, Production prod) {
    }

    private Scene scene() {
        Environment env = new Environment();
        env.setCode("SIM" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + env.getCode());
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        return new Scene(env, chain, prod);
    }

    private Job job(Scene s, String payload, int retries) {
        Job j = new Job();
        j.setChainId(s.chain.getId());
        j.setName("sim-" + SEQ.incrementAndGet());
        j.setType(JobType.SIMULE);
        j.setTaskPayload(payload);
        j.setRetryCount(retries);
        return jobRepository.save(j);
    }

    private final Map<Long, Job> jobsParEtape = new java.util.HashMap<>();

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
        r.setScheduledAt(Instant.now());
        return runRepository.save(r);
    }

    private Run relire(Run run) {
        return runRepository.findById(run.getId()).orElseThrow();
    }

    private ProductionStatus statutProd(Scene s) {
        return productionRepository.findById(s.prod.getId()).orElseThrow().getStatus();
    }
}
