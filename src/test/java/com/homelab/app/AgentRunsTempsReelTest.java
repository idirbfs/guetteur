package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.agent.AgentService;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.EvenementTempsReel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code AGENT_UPDATED} dû aux runs d'un agent (remise, fin) : limité à un par agent et par fenêtre
 * ({@code scheduler.agents.evenement-runs-ms}), le dernier changement étant toujours annoncé.
 */
@SpringBootTest(properties = {"scheduler.agents.evenement-runs-ms=300"})
class AgentRunsTempsReelTest {

    private static final long FENETRE_MS = 300;
    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final List<EvenementTempsReel> VUS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Capture {
        @Bean
        AbonneEvenements captureAgentRuns() {
            return VUS::add;
        }
    }

    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired RunStateService runState;
    @Autowired com.homelab.app.tempsreel.PublicateurTempsReel publicateur;

    @BeforeEach
    void vider() {
        VUS.clear();
    }

    @Test
    void rafaleDeRemisesEtDeFinsBorneeEtDernierChangementAnnonce() throws Exception {
        Long agent = agent();
        Job job = jobAgent(agent);
        List<Run> prets = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            prets.add(runPending(job));
        }
        VUS.clear();

        long debut = System.nanoTime();
        for (Run r : prets) {
            String lancement = UUID.randomUUID().toString();
            assertThat(runState.remettreAgentLot(agent, Map.of(r.getId(), lancement))).containsExactly(r.getId());
            assertThat(runState.terminerAgent(r.getId(), lancement, RunStatus.DONE_OK, 0, "ok", Instant.now())).isTrue();
            TimeUnit.MILLISECONDS.sleep(10);
        }
        long dureeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - debut);
        Instant dernierChangement = Instant.now();

        attendreCalme(FENETRE_MS * 3);

        List<EvenementTempsReel> agentUpdated = deLAgent(agent);
        assertThat(agentUpdated).isNotEmpty();
        assertThat(agentUpdated.size()).as("borné par durée/fenêtre + 2 (durée %d ms)", dureeMs)
                .isLessThanOrEqualTo((int) (dureeMs / FENETRE_MS) + 2);
        // la mise à jour finale part après le dernier changement : aucun changement perdu
        Instant dernier = agentUpdated.get(agentUpdated.size() - 1).ts();
        assertThat(dernier).isAfterOrEqualTo(dernierChangement.minusMillis(5));
    }

    @Test
    void deuxAgentsIndependants() throws Exception {
        Long a = agent();
        Long b = agent();
        Run ra = runPending(jobAgent(a));
        Run rb = runPending(jobAgent(b));
        VUS.clear();

        // A : trois changements rapprochés ; B : un seul
        remettre(a, ra);
        remettre(b, rb);
        runState.terminerAgent(ra.getId(), lancementDe(ra), RunStatus.DONE_OK, 0, "ok", Instant.now());

        attendreCalme(FENETRE_MS * 3);
        // chaque agent a reçu son premier événement tout de suite, A un second (fin de fenêtre) ; B jamais celui de A
        assertThat(deLAgent(b)).hasSize(1);
        assertThat(deLAgent(a)).hasSize(2);
    }

    @Test
    void aucunEvenementSiRienNeChange() throws Exception {
        Long a = agent();
        runPending(jobAgent(a));
        VUS.clear();

        TimeUnit.MILLISECONDS.sleep(FENETRE_MS * 3);

        assertThat(deLAgent(a)).isEmpty();
    }

    @Test
    void unRunNonAgentNAnnonceAucunAgent() throws Exception {
        Job shell = job(JobType.SHELL);
        shell.setTaskPayload("echo ok");
        Run r = runPending(jobs.save(shell));
        VUS.clear();

        publicateur.publier(EvenementTempsReel.run(r.getId(), "RUNNING"));

        sonder(() -> VUS.stream().anyMatch(e -> r.getId().equals(e.runId())));
        TimeUnit.MILLISECONDS.sleep(FENETRE_MS * 2);
        assertThat(VUS).noneMatch(e -> e.type() == EvenementTempsReel.Type.AGENT_UPDATED);
    }

    // ------------------------------------------------------------------ outils

    private static void sonder(java.util.function.BooleanSupplier c) throws InterruptedException {
        long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!c.getAsBoolean() && System.nanoTime() < fin) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertThat(c.getAsBoolean()).isTrue();
    }

    private final Map<Long, String> lancements = new LinkedHashMap<>();

    private void remettre(Long agent, Run r) {
        String l = UUID.randomUUID().toString();
        lancements.put(r.getId(), l);
        assertThat(runState.remettreAgentLot(agent, Map.of(r.getId(), l))).containsExactly(r.getId());
    }

    private String lancementDe(Run r) {
        return lancements.get(r.getId());
    }

    private List<EvenementTempsReel> deLAgent(Long agent) {
        return VUS.stream().filter(e -> e.type() == EvenementTempsReel.Type.AGENT_UPDATED && agent.equals(e.agentId()))
                .toList();
    }

    /** Attend qu'aucun nouvel événement ne soit arrivé pendant {@code ms}. */
    private void attendreCalme(long ms) throws InterruptedException {
        int taille;
        do {
            taille = VUS.size();
            TimeUnit.MILLISECONDS.sleep(ms);
        } while (VUS.size() != taille);
    }

    private Long agent() {
        return agentService.creer("rt-runs-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, 200, "test")
                .agent().getId();
    }

    private Job jobAgent(Long agentId) {
        Job job = job(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/scripts/x.sh\"}");
        job.setAgent(agents.findById(agentId).orElseThrow());
        return jobs.save(job);
    }

    private Job job(JobType type) {
        Application app = new Application();
        app.setCode("RR" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App runs agents");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-rr-" + SEQ.incrementAndGet());
        job.setType(type);
        job.setTimeoutSeconds(60);
        return job;
    }

    private Run runPending(Job job) {
        Chain chain = new Chain();
        chain.setApplication(JobsDeTest.applicationDe(chains, job));
        chain.setName("chaine-rr-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2035, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
    }
}
