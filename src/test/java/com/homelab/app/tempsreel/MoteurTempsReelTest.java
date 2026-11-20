package com.homelab.app.tempsreel;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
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
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.web.ConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les événements suivent les vraies transitions du moteur (exécution SHELL réelle via {@code Engine}) et les actions
 * opérateur : chaque transition de run ou de production est annoncée une fois validée en base.
 */
class MoteurTempsReelTest extends AbstractTempsReelTest {

    private static final AtomicInteger NUMERO = new AtomicInteger();

    @Autowired Engine engine;
    @Autowired RunScheduler runScheduler;
    @Autowired OperatorService operatorService;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired com.homelab.app.agent.AgentService agentService;
    @Autowired com.homelab.app.repository.AgentRepository agentRepository;
    @Autowired com.homelab.app.scheduler.run.RunStateService runState;
    @Autowired com.homelab.app.agent.ResultatsAgent resultatsAgent;

    // ---- exécution réelle ----

    @Test
    void uneExecutionShellReussieEstAnnonceeDeBoutEnBout() throws Exception {
        Fx f = new Fx(null);
        ChainStep etape = f.step("ok", "echo ok");
        JobTrigger declencheur = f.declencheurManuel();
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            Production production = engine.fire(declencheur.getId());
            List<JsonNode> trames = tickerJusqua(client, f.chain.getId(),
                    est("PRODUCTION_UPDATED", "DONE_OK"));

            Run run = runRepository.findByProductionIdAndChainStepId(production.getId(), etape.getId()).get(0);
            assertThat(trames).allSatisfy(t -> {
                assertThat(t.get("chainId").asLong()).isEqualTo(f.chain.getId());
                assertThat(t.get("productionId").asLong()).isEqualTo(production.getId());
                assertThat(Instant.parse(t.get("ts").asText())).isNotNull();
            });
            assertThat(resume(trames)).containsSubsequence(
                    "PRODUCTION_UPDATED:PENDING", "RUN_UPDATED:PENDING", "RUN_UPDATED:RUNNING",
                    "RUN_UPDATED:DONE_OK", "PRODUCTION_UPDATED:DONE_OK");
            assertThat(resume(trames)).contains("PRODUCTION_UPDATED:RUNNING");
            assertThat(trames.stream().filter(t -> t.get("type").asText().equals("RUN_UPDATED")))
                    .allSatisfy(t -> assertThat(t.get("runId").asLong()).isEqualTo(run.getId()));
            assertThat(trames.stream().filter(t -> t.get("type").asText().equals("PRODUCTION_UPDATED")))
                    .allSatisfy(t -> assertThat(t.get("runId").isNull()).isTrue());
            // un événement n'annonce jamais un état non validé : DONE_OK est déjà en base à sa réception
            assertThat(runRepository.findById(run.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);
            assertThat(productionRepository.findById(production.getId()).orElseThrow().getStatus())
                    .isEqualTo(ProductionStatus.DONE_OK);
        } finally {
            client.fermer();
        }
    }

    @Test
    void uneExecutionEnEchecEstAnnoncee() throws Exception {
        Fx f = new Fx(null);
        f.step("ko", "exit 1");
        JobTrigger declencheur = f.declencheurManuel();
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            engine.fire(declencheur.getId());
            List<JsonNode> trames = tickerJusqua(client, f.chain.getId(), est("PRODUCTION_UPDATED", "DONE_KO"));
            assertThat(resume(trames)).contains("RUN_UPDATED:DONE_KO", "PRODUCTION_UPDATED:DONE_KO");
        } finally {
            client.fermer();
        }
    }

    @Test
    void laRepriseEstAnnonceeEtLeMoteurPoursuit() throws Exception {
        Fx f = new Fx(null);
        f.step("ko", "exit 1");
        JobTrigger declencheur = f.declencheurManuel();
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            Production production = engine.fire(declencheur.getId());
            tickerJusqua(client, f.chain.getId(), est("PRODUCTION_UPDATED", "DONE_KO"));

            operatorService.resumeProduction(production.getId(), "test");

            JsonNode reprise = client.attendre(est("PRODUCTION_UPDATED", "RUNNING"), 10_000);
            assertThat(reprise).as("PRODUCTION_UPDATED RUNNING après la reprise").isNotNull();
            assertThat(reprise.get("productionId").asLong()).isEqualTo(production.getId());
        } finally {
            client.fermer();
        }
    }

    // ---- remise à un agent distant ----

    @Test
    void laRemiseDUnRunAgentEstAnnonceeMaisPasLAccuseNiLeRenvoi() throws Exception {
        Fx f = new Fx(ProductionStatus.RUNNING);
        ChainStep etape = f.step("A", "inutilise");
        Long agentId = agentService.creer("rt-agent-" + NUMERO.incrementAndGet() + "-" + System.nanoTime(), null, null,
                "test").agent().getId();
        Job job = jobRepository.findById(etape.getJob().getId()).orElseThrow();
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/x.sh\"}");
        job.setAgent(agentRepository.findById(agentId).orElseThrow());
        jobRepository.save(job);
        Run run = f.run(etape, RunStatus.PENDING);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            String lancementId = java.util.UUID.randomUUID().toString();
            assertThat(runState.remettreAgent(run.getId(), agentId, lancementId)).isTrue();
            JsonNode trame = client.attendre(estRun(run, "RUNNING"), 10_000);
            assertThat(trame).as("PENDING -> RUNNING d'un run AGENT annoncé").isNotNull();
            assertThat(trame.get("productionId").asLong()).isEqualTo(f.production.getId());
            assertThat(trame.get("chainId").asLong()).isEqualTo(f.chain.getId());

            // accusé et renvoi : UPDATE ciblés sans changement de statut, donc sans événement
            assertThat(runState.marquerRenvoi(run.getId(), lancementId, Instant.now().plusSeconds(3600))).isTrue();
            assertThat(runState.marquerRecu(agentId, lancementId)).isTrue();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(f.chain.getId(), "SENTINELLE")));
            List<JsonNode> suivantes = new ArrayList<>();
            JsonNode t;
            while ((t = client.suivante(10_000)) != null && !"CHAIN_UPDATED".equals(t.get("type").asText())) {
                suivantes.add(t);
            }
            assertThat(t).as("sentinelle reçue").isNotNull();
            assertThat(suivantes).noneMatch(x -> "RUN_UPDATED".equals(x.get("type").asText()));
        } finally {
            client.fermer();
        }
    }

    @Test
    void leFiniDUnAgentEstAnnonceAvecLeStatutObtenu() throws Exception {
        Fx f = new Fx(ProductionStatus.RUNNING);
        ChainStep etape = f.step("A", "inutilise");
        Long agentId = agentService.creer("rt-fini-" + NUMERO.incrementAndGet() + "-" + System.nanoTime(), null, null,
                "test").agent().getId();
        Job job = jobRepository.findById(etape.getJob().getId()).orElseThrow();
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/x.sh\"}");
        job.setAgent(agentRepository.findById(agentId).orElseThrow());
        job.setRetryCount(2); // la fixture crée le run PENDING à la tentative 1 : la remise en fait la 2e sur 3
        job.setRetryDelaySeconds(0);
        jobRepository.save(job);
        Run run = f.run(etape, RunStatus.PENDING);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            String l1 = java.util.UUID.randomUUID().toString();
            assertThat(runState.remettreAgent(run.getId(), agentId, l1)).isTrue();
            assertThat(client.attendre(estRun(run, "RUNNING"), 10_000)).isNotNull();

            // échec avec relance : RUNNING -> PENDING annoncé
            assertThat(resultatsAgent.appliquer(agentId,
                    new com.homelab.app.agent.protocole.MessageAgent.Fini(l1, 1, Instant.now(), "ko", null))).isTrue();
            assertThat(client.attendre(estRun(run, "PENDING"), 10_000)).as("relance annoncée").isNotNull();

            String l2 = java.util.UUID.randomUUID().toString();
            assertThat(runState.remettreAgent(run.getId(), agentId, l2)).isTrue();
            assertThat(client.attendre(estRun(run, "RUNNING"), 10_000)).isNotNull();
            assertThat(resultatsAgent.appliquer(agentId,
                    new com.homelab.app.agent.protocole.MessageAgent.Fini(l2, 0, Instant.now(), "ok", null))).isTrue();
            JsonNode fin = client.attendre(estRun(run, "DONE_OK"), 10_000);
            assertThat(fin).as("FINI annoncé avec le statut final").isNotNull();
            assertThat(fin.get("productionId").asLong()).isEqualTo(f.production.getId());
        } finally {
            client.fermer();
        }
    }

    // ---- actions opérateur ----

    @Test
    void maintienEtLiberationDUnRun() throws Exception {
        Fx f = new Fx(ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        f.run(a, RunStatus.RUNNING); // sans process : bloque B
        Run runB = f.run(b, RunStatus.WAITING);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            operatorService.holdRun(runB.getId(), "test");
            JsonNode maintenu = client.attendre(estRun(runB, "HELD"), 10_000);
            assertThat(maintenu).isNotNull();
            assertThat(maintenu.get("productionId").asLong()).isEqualTo(f.production.getId());
            assertThat(maintenu.get("chainId").asLong()).isEqualTo(f.chain.getId());

            operatorService.releaseRun(runB.getId(), "test");
            assertThat(client.attendre(estRun(runB, "WAITING"), 10_000)).isNotNull();
        } finally {
            client.fermer();
        }
    }

    @Test
    void arretDUnRunEtDeLaProduction() throws Exception {
        Fx f = new Fx(ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        ChainStep b = f.step("B", "true");
        f.dep(b, a, DependencyCondition.ON_SUCCESS);
        Run runA = f.run(a, RunStatus.RUNNING);
        f.run(b, RunStatus.WAITING);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            operatorService.abortRun(runA.getId(), "test");
            assertThat(client.attendre(estRun(runA, "ABORTED"), 10_000)).isNotNull();
        } finally {
            client.fermer();
        }

        Fx g = new Fx(ProductionStatus.RUNNING);
        ChainStep c = g.step("C", "true");
        g.run(c, RunStatus.WAITING);
        ClientWs autre = connecterAbonne(g.chain.getId());
        try {
            operatorService.abortProduction(g.production.getId(), "test");
            JsonNode trame = autre.attendre(est("PRODUCTION_UPDATED", "ABORTED"), 10_000);
            assertThat(trame).isNotNull();
            assertThat(trame.get("productionId").asLong()).isEqualTo(g.production.getId());
        } finally {
            autre.fermer();
        }
    }

    @Test
    void forcerOkEtRelances() throws Exception {
        Fx f = new Fx(ProductionStatus.DONE_KO);
        ChainStep a = f.step("A", "exit 1");
        Run runA = f.run(a, RunStatus.DONE_KO);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            operatorService.forceOk(runA.getId(), "test");
            assertThat(client.attendre(estRun(runA, "DONE_OK"), 10_000)).as("run forcé OK").isNotNull();
            assertThat(client.attendre(est("PRODUCTION_UPDATED", "RUNNING"), 10_000))
                    .as("production rouverte").isNotNull();
        } finally {
            client.fermer();
        }

        Fx g = new Fx(ProductionStatus.DONE_OK);
        ChainStep b = g.step("B", "true");
        Run runB = g.run(b, RunStatus.DONE_OK);
        ClientWs autre = connecterAbonne(g.chain.getId());
        try {
            Run nouveau = operatorService.rerunRun(runB.getId(), "test");
            JsonNode relance = autre.attendre(estRun(nouveau, "PENDING"), 10_000);
            assertThat(relance).as("RUN_UPDATED du nouveau run").isNotNull();
            assertThat(nouveau.getId()).isNotEqualTo(runB.getId());
        } finally {
            autre.fermer();
        }

        Fx h = new Fx(ProductionStatus.DONE_OK);
        ChainStep c = h.step("C", "true");
        h.run(c, RunStatus.DONE_OK);
        ClientWs dernier = connecterAbonne(h.chain.getId());
        try {
            operatorService.rerunProduction(h.production.getId(), "test");
            JsonNode trame = dernier.attendre(est("PRODUCTION_UPDATED", "PENDING"), 10_000);
            assertThat(trame).isNotNull();
            assertThat(trame.get("productionId").asLong()).isEqualTo(h.production.getId());
        } finally {
            dernier.fermer();
        }
    }

    @Test
    void uneActionRefuseeNEmetRien() throws Exception {
        Fx f = new Fx(ProductionStatus.DONE_OK);
        ChainStep a = f.step("A", "true");
        Run runA = f.run(a, RunStatus.DONE_OK);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            assertThatThrownBy(() -> operatorService.forceOk(runA.getId(), "test"))
                    .isInstanceOf(ConflictException.class);
            assertThatThrownBy(() -> operatorService.resumeProduction(f.production.getId(), "test"))
                    .isInstanceOf(ConflictException.class);
            // sentinelle : la sentinelle est abonnée via un second client sans filtre
            ClientWs temoin = connecter();
            try {
                long sentinelle = emettreSentinelle();
                assertThat(jusquALaSentinelle(temoin, sentinelle)).noneMatch(
                        t -> t.get("chainId").asLong() == f.chain.getId());
            } finally {
                temoin.fermer();
            }
            assertThat(client.videLaFile()).isEmpty();
        } finally {
            client.fermer();
        }
    }

    @Test
    void reconciliationDUnOrphelin() throws Exception {
        Fx f = new Fx(ProductionStatus.RUNNING);
        ChainStep a = f.step("A", "true");
        Run orphelin = f.run(a, RunStatus.RUNNING);
        orphelin.setStartedAt(Instant.now().minusSeconds(3 * 3600));
        runRepository.save(orphelin);
        ClientWs client = connecterAbonne(f.chain.getId());
        try {
            runScheduler.reconcileOrphans();
            assertThat(client.attendre(estRun(orphelin, "DONE_KO"), 10_000)).isNotNull();
        } finally {
            client.fermer();
        }
    }

    // ---- outils ----

    private ClientWs connecterAbonne(long chaine) throws Exception {
        ClientWs client = connecter();
        client.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + chaine + "]}");
        client.envoyer("{\"action\":\"ping\"}");
        client.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);
        return client;
    }

    /** Fait tourner le moteur et lit les trames de la chaîne jusqu'à la trame voulue (incluse). */
    private List<JsonNode> tickerJusqua(ClientWs client, long chaine, Predicate<JsonNode> fin) throws Exception {
        List<JsonNode> lues = new ArrayList<>();
        long limite = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < limite) {
            engine.tick();
            JsonNode trame;
            while ((trame = client.suivante(150)) != null) {
                // trames sans chaîne (RUNS_UPDATED, INSTANCE_UPDATED…) : ignorées
                if (trame.hasNonNull("chainId") && trame.get("chainId").asLong() == chaine) {
                    lues.add(trame);
                    if (fin.test(trame)) {
                        return lues;
                    }
                }
            }
        }
        throw new AssertionError("trame attendue absente ; reçu : " + resume(lues));
    }

    private static List<String> resume(List<JsonNode> trames) {
        return trames.stream().map(t -> t.get("type").asText() + ":"
                + (t.get("status").isNull() ? "-" : t.get("status").asText())).toList();
    }

    private static Predicate<JsonNode> est(String type, String statut) {
        return t -> t.get("type").asText().equals(type)
                && !t.get("status").isNull() && t.get("status").asText().equals(statut);
    }

    private static Predicate<JsonNode> estRun(Run run, String statut) {
        return est("RUN_UPDATED", statut).and(t -> t.get("runId").asLong() == run.getId());
    }

    /** Jeu de données : une application, une chaîne et sa production (aucune si le statut est {@code null}). */
    private class Fx {
        final Environment app;
        final Chain chain;
        final Production production;
        int ordre = 0;

        Fx(ProductionStatus statut) {
            String code = "RT" + NUMERO.incrementAndGet() + "-" + System.nanoTime() % 100000;
            Environment a = new Environment();
            a.setCode(code);
            app = environmentRepository.save(a);
            Chain c = new Chain();
            c.setEnvironment(app);
            c.setName("chaine-" + code);
            chain = chainRepository.save(c);
            if (statut == null) {
                production = null; // la production est créée par le moteur (Engine.fire)
                return;
            }
            Production p = new Production();
            p.setChain(chain);
            p.setDateProduction(LocalDate.now().minusDays(400 + NUMERO.get()));
            p.setStatus(statut);
            p.setStartedAt(Instant.now().minusSeconds(600));
            if (statut == ProductionStatus.DONE_KO || statut == ProductionStatus.DONE_OK) {
                p.setEndedAt(Instant.now().minusSeconds(60));
            }
            production = productionRepository.save(p);
        }

        ChainStep step(String nom, String commande) {
            Job job = new Job();
            job.setChainId(chain.getId());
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

        Run run(ChainStep step, RunStatus statut) {
            Run r = new Run();
            r.setProduction(production);
            r.setChainStep(step);
            r.setJob(step.getJob());
            r.setStatus(statut);
            r.setAttempt(statut == RunStatus.WAITING ? 0 : 1);
            r.setScheduledAt(Instant.now().minusSeconds(600));
            if (statut != RunStatus.WAITING && statut != RunStatus.PENDING) {
                r.setStartedAt(Instant.now().minusSeconds(300));
            }
            if (statut == RunStatus.DONE_OK || statut == RunStatus.DONE_KO) {
                r.setEndedAt(Instant.now().minusSeconds(120));
                r.setExitCode(statut == RunStatus.DONE_OK ? 0 : 1);
            }
            return runRepository.save(r);
        }

        JobTrigger declencheurManuel() {
            JobTrigger t = new JobTrigger();
            t.setTargetType(TargetType.CHAIN);
            t.setTargetId(chain.getId());
            t.setScheduleType(ScheduleType.MANUAL);
            t.setEnabled(true);
            return triggerRepository.save(t);
        }
    }
}
