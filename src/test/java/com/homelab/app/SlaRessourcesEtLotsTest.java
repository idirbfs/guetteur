package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.RessourceJeton;
import com.homelab.app.domain.RessourceType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.run.RunStateService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * SLA hors attente de jetons de ressources, mesure hors des transactions de CAS, CAS par lot de 100 runs et remise de
 * deux agents en parallèle.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "scheduler.agents.relecture-ms=3600000")
class SlaRessourcesEtLotsTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);

    @LocalServerPort int port;
    @Autowired MeterRegistry registry;
    @Autowired MetriquesSla sla;
    @Autowired RunStateService runState;
    @Autowired RemiseDesRuns remise;
    @Autowired AgentService agentService;
    @Autowired AgentRegistry registre;
    @Autowired AgentRepository agents;
    @Autowired RunRepository runs;
    @Autowired JobRepository jobs;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ProductionRepository productions;
    @Autowired RessourceRepository ressources;
    @Autowired JobRessourceRepository liens;
    @Autowired RessourceJetonRepository jetons;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
    }

    private record Scene(Application app, Chain chain, Production production) {
    }

    private Scene scene() {
        Application app = new Application();
        app.setCode("SLR" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("sla ressources");
        app = applications.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + app.getCode());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2034, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        return new Scene(app, chain, productions.save(p));
    }

    private Job job(Scene s, JobType type) {
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chains, s.app()));
        j.setName("job-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        j.setType(type);
        j.setTaskPayload(type == JobType.AGENT ? "{\"script\": \"/x.sh\"}" : "true");
        return jobs.save(j);
    }

    private Run run(Scene s, Job j, Instant creneau) {
        Run r = new Run();
        r.setProduction(s.production());
        r.setJob(j);
        r.setScheduledAt(creneau);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
    }

    /** Le job du run consomme une ressource et son jeton a été acquis à {@code acquisLe}. */
    private void avecJeton(Scene s, Job j, Run r, Instant acquisLe) {
        Ressource res = new Ressource();
        res.setEnvironment(s.chain().getEnvironment());
        res.setName("res-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        res.setType(RessourceType.MUTEX);
        res.setCapacite(1);
        res = ressources.save(res);
        liens.save(new JobRessource(j.getId(), res.getId(), 1));
        jetons.saveAndFlush(new RessourceJeton(r.getId(), res.getId(), 1, acquisLe));
    }

    private Timer retard(Scene s, String type) {
        return registry.find("scheduler_run_retard_demarrage")
                .tags("application", s.app().getCode(), "chaine", s.chain().getName(), "type", type).timer();
    }

    // ------------------------------------------------------------------ SLA et ressources

    @Test
    void lAttenteDeJetonsEstExclueDuRetardEnLot() {
        Scene s = scene();
        Job j = job(s, JobType.SHELL);
        // créneau il y a 1 h, jeton acquis il y a 300 ms : seul l'écart acquis_le -> démarrage est un retard
        Run r = run(s, j, Instant.now().minusSeconds(3600));
        avecJeton(s, j, r, Instant.now().minusMillis(300));

        assertThat(runState.markRunningLot(List.of(r))).containsExactly(r.getId());
        assertThat(sla.attendreMesures(DELAI)).isTrue();

        Timer t = retard(s, "SHELL");
        assertThat(t).isNotNull();
        assertThat(t.count()).isEqualTo(1);
        assertThat(t.totalTime(TimeUnit.MILLISECONDS)).isBetween(300.0, 30_000.0);
        assertThat(registry.find("scheduler_run_retard_demarrage").tags("application", s.app().getCode(),
                "origine", "reprise").timer()).as("pas classé en reprise : l'attente de jetons est exclue").isNull();
    }

    @Test
    void lAttenteDeJetonsEstExclueDuRetardUnitaire() {
        Scene s = scene();
        Job j = job(s, JobType.SHELL);
        Run r = run(s, j, Instant.now().minusSeconds(3600));
        avecJeton(s, j, r, Instant.now().minusMillis(300));

        assertThat(runState.markRunning(r)).isTrue();

        Timer t = retard(s, "SHELL");
        assertThat(t.totalTime(TimeUnit.MILLISECONDS)).isBetween(300.0, 30_000.0);
    }

    @Test
    void sansRessourceLeRetardResteDepuisLeCreneauEnLot() {
        Scene s = scene();
        Run r = run(s, job(s, JobType.SHELL), Instant.now().minusSeconds(20));

        assertThat(runState.markRunningLot(List.of(r))).containsExactly(r.getId());
        assertThat(sla.attendreMesures(DELAI)).isTrue();

        assertThat(retard(s, "SHELL").totalTime(TimeUnit.MILLISECONDS)).isBetween(20_000.0, 120_000.0);
    }

    @Test
    void laMesureEstJusteMemeSiLeRunTermineAvantElle() {
        Scene s = scene();
        Job j = job(s, JobType.SHELL);
        Run r = run(s, j, Instant.now().minusSeconds(3600));
        avecJeton(s, j, r, Instant.now().minusMillis(400));
        Instant demarre = Instant.now();
        // la mesure part au commit de CETTE transaction, après que le job a fini et rendu ses jetons
        tx.executeWithoutResult(st -> {
            Map<Long, Instant> acquis = sla.acquisDesRuns(List.of(r.getId()));
            assertThat(acquis).containsKey(r.getId());
            sla.mesurerApresCommit(List.of(new MetriquesSla.Demarrage(r.getId(), demarre, acquis.get(r.getId()))));
            jdbc.update("delete from ressource_jeton where run_id = ?", r.getId());
            jdbc.update("update run set status = 'DONE_OK', ended_at = ? where id = ?",
                    java.sql.Timestamp.from(Instant.now()), r.getId());
        });
        assertThat(sla.attendreMesures(DELAI)).isTrue();

        assertThat(jetons.existsByRunId(r.getId())).isFalse();
        Timer t = retard(s, "SHELL");
        assertThat(t).isNotNull();
        assertThat(t.totalTime(TimeUnit.MILLISECONDS)).isBetween(400.0, 30_000.0);
    }

    // ------------------------------------------------------------------ CAS par lot de 100 runs

    @Test
    void remiseParLotDeCentRunsMemesEffetsEtDuree() throws Exception {
        Declare a = declarer(500);
        Scene s = scene();
        Job j = job(s, JobType.AGENT);
        j.setAgent(agents.findById(a.id()).orElseThrow());
        j = jobs.save(j);
        Map<Long, String> lancements = new LinkedHashMap<>();
        List<Run> crees = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Run r = run(s, j, Instant.now().minusSeconds(5));
            crees.add(r);
            lancements.put(r.getId(), UUID.randomUUID().toString());
        }
        long t0 = System.nanoTime();
        Set<Long> pris = runState.remettreAgentLot(a.id(), lancements);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.println("[MESURE] CAS de remise de 100 runs : " + ms + " ms");
        assertThat(sla.attendreMesures(DELAI)).isTrue();

        assertThat(pris).hasSize(100);
        for (Run r : crees) {
            Run lu = runs.findById(r.getId()).orElseThrow();
            assertThat(lu.getStatus()).isEqualTo(RunStatus.RUNNING);
            assertThat(lu.getAttempt()).isEqualTo(1);
            assertThat(lu.getAgent().getId()).isEqualTo(a.id());
            assertThat(lu.getLancementId()).isEqualTo(lancements.get(r.getId()));
            assertThat(lu.getRemisLe()).isNotNull();
            assertThat(lu.getStartedAt()).isNotNull();
        }
        assertThat(retard(s, "AGENT").count()).isEqualTo(100);
        // un second CAS ne reprend rien
        assertThat(runState.remettreAgentLot(a.id(), lancements)).isEmpty();
    }

    @Test
    void lesPlacesLimitentLeLotEtUnRunSansJetonEstEcarte() throws Exception {
        Declare a = declarer(3);
        Scene s = scene();
        Job j = job(s, JobType.AGENT);
        j.setAgent(agents.findById(a.id()).orElseThrow());
        j = jobs.save(j);
        Job avecRessource = job(s, JobType.AGENT);
        avecRessource.setAgent(agents.findById(a.id()).orElseThrow());
        avecRessource = jobs.save(avecRessource);
        Run sansJeton = run(s, avecRessource, Instant.now());
        Ressource res = new Ressource();
        res.setEnvironment(s.chain().getEnvironment());
        res.setName("res-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        res.setType(RessourceType.MUTEX);
        res.setCapacite(1);
        res = ressources.save(res);
        liens.save(new JobRessource(avecRessource.getId(), res.getId(), 1));
        Map<Long, String> lancements = new LinkedHashMap<>();
        lancements.put(sansJeton.getId(), UUID.randomUUID().toString());
        for (int i = 0; i < 5; i++) {
            lancements.put(run(s, j, Instant.now()).getId(), UUID.randomUUID().toString());
        }

        Set<Long> pris = runState.remettreAgentLot(a.id(), lancements);

        assertThat(pris).hasSize(3).doesNotContain(sansJeton.getId());
        assertThat(runs.statutDe(sansJeton.getId())).isEqualTo(RunStatus.PENDING);
    }

    // ------------------------------------------------------------------ deux agents en parallèle

    @Test
    void deuxAgentsSontRemisEnParallele() throws Exception {
        Declare a = declarer(50);
        Declare b = declarer(50);
        FauxAgent fa = connecter(a);
        FauxAgent fb = connecter(b);
        Scene s = scene();
        Job ja = jobAgentDe(s, a);
        Job jb = jobAgentDe(s, b);
        for (int i = 0; i < 20; i++) {
            run(s, ja, Instant.now());
            run(s, jb, Instant.now());
        }

        // la remise de l'agent A est « bloquée » (verrou de remise tenu) : celle de B passe quand même
        remise.verrouDeLAgent(a.id()).lock();
        try {
            remise.signaler(a.id());
            remise.signaler(b.id());
            for (int i = 0; i < 20; i++) {
                fb.attendre(MessageAgent.Lancer.class, DELAI);
            }
            assertThat(runsDe(a)).as("A attend son verrou : aucun run remis").isZero();
        } finally {
            remise.verrouDeLAgent(a.id()).unlock();
        }
        for (int i = 0; i < 20; i++) {
            fa.attendre(MessageAgent.Lancer.class, DELAI);
        }
        assertThat(runsDe(a)).isEqualTo(20);
        assertThat(runsDe(b)).isEqualTo(20);
    }

    private int runsDe(Declare a) {
        return jdbc.queryForObject("select count(*) from run where agent_id = ? and status = 'RUNNING'",
                Integer.class, a.id());
    }

    private Job jobAgentDe(Scene s, Declare a) {
        Job j = job(s, JobType.AGENT);
        j.setAgent(agents.findById(a.id()).orElseThrow());
        return jobs.save(j);
    }

    // ------------------------------------------------------------------ outils

    private record Declare(Long id, String nom, String jeton) {
    }

    private Declare declarer(Integer runsMax) {
        String nom = "slr-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, runsMax, "test");
        return new Declare(cree.agent().getId(), nom, cree.jeton());
    }

    private FauxAgent connecter(Declare a) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.direBonjour(a.nom(), "1.0.0");
        sonder("agent connecté ici", () -> registre.estConnecteIci(a.id()));
        Instant avant = agents.findById(a.id()).orElseThrow().getDernierContact();
        long fin = System.nanoTime() + DELAI.toNanos();
        while (true) { // BONJOUR traité (remise comprise) avant de créer les runs du test
            fa.battre(0);
            long tour = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < tour) {
                Instant contact = agents.findById(a.id()).orElseThrow().getDernierContact();
                if (contact != null && !contact.equals(avant)) {
                    return fa;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            if (System.nanoTime() > fin) {
                fail("BONJOUR non traité");
            }
        }
    }

    private static void sonder(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + DELAI.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) {
                fail("Condition non atteinte en " + DELAI + " : " + quoi);
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }
}
