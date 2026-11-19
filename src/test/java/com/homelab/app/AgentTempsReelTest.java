package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.SessionAgent;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.ClientWs;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Temps réel et agents (spec §5.1) : {@code AGENT_UPDATED} vers les clients UI, et réveil de la remise par un
 * {@code RUN_UPDATED PENDING} vu localement ou lu dans l'outbox d'une autre réplique.
 *
 * <p>Outbox activée ici seulement (relue toutes les 100 ms). La relecture « filet » de la remise est repoussée à une
 * heure : un {@code LANCER} reçu ne peut venir que du réveil par événement, jamais du filet de 5 s.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "scheduler.realtime.outbox-enabled=true", "scheduler.realtime.outbox-poll-ms=100",
        "scheduler.agents.relecture-ms=3600000"})
class AgentTempsReelTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String PAYLOAD = "{\"script\": \"/opt/scripts/x.sh\"}";
    private static final String AUTRE_REPLIQUE = "autre-replique-test";

    /** Abonné de test : retient les événements que la réplique reçoit (diffusés localement ou lus dans l'outbox). */
    static final List<EvenementTempsReel> VUS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Capture {
        @Bean
        AbonneEvenements captureDesEvenements() {
            return VUS::add;
        }
    }

    @LocalServerPort int port;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired PublicateurTempsReel publicateur;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired JdbcTemplate jdbc;
    @Autowired RunStateService runState;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    private final List<FauxAgent> agentsOuverts = new ArrayList<>();
    private final List<ClientWs> clientsOuverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        agentsOuverts.forEach(FauxAgent::close);
        clientsOuverts.forEach(ClientWs::fermer);
        VUS.clear();
    }

    // ------------------------------------------------------------------ AGENT_UPDATED

    @Test
    void connexionPublieAgentUpdated() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId();
        ClientWs ui = clientUi();

        connecter(cree.agent().getNom(), cree.jeton());

        JsonNode trame = ui.attendre(t -> aAgent(t, id), 10_000);
        assertThat(trame).isNotNull();
        // contrat de la trame : exactement type, agentId, ts
        assertThat(trame.fieldNames()).toIterable().containsExactly("type", "agentId", "ts");
        assertThat(trame.get("type").asText()).isEqualTo("AGENT_UPDATED");
        assertThat(Instant.parse(trame.get("ts").asText())).isNotNull();
    }

    @Test
    void deconnexionSuspensionEtModificationPublientAgentUpdated() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId();
        FauxAgent fa = connecter(cree.agent().getNom(), cree.jeton());
        ClientWs ui = clientUi();
        ui.videLaFile();

        agentService.suspendre(id, "test");
        assertThat(ui.attendre(t -> aAgent(t, id), 10_000)).as("suspension").isNotNull();
        ui.videLaFile();

        agentService.modifier(id, "nouvelle description", null, "test");
        assertThat(ui.attendre(t -> aAgent(t, id), 10_000)).as("modification").isNotNull();
        ui.videLaFile();

        SessionAgent s = registre.session(id).orElseThrow();
        fa.close();
        sonder("session terminée", s::estTerminee);
        assertThat(ui.attendre(t -> aAgent(t, id), 10_000)).as("déconnexion").isNotNull();
    }

    @Test
    void unAgentUpdatedLuDansLOutboxEstPousseAuxClientsUi() throws Exception {
        ClientWs ui = clientUi();
        long id = 987_654L + SEQ.incrementAndGet();

        jdbc.update("insert into realtime_event (origin, type, chain_id, agent_id, created_at)"
                + " values (?, 'AGENT_UPDATED', null, ?, ?)", AUTRE_REPLIQUE, id, Timestamp.from(Instant.now()));

        JsonNode trame = ui.attendre(t -> aAgent(t, id), 10_000);
        assertThat(trame).as("AGENT_UPDATED d'une autre réplique").isNotNull();
        assertThat(trame.fieldNames()).toIterable().containsExactly("type", "agentId", "ts");
    }

    // ------------------------------------------------------------------ réveil de la remise

    @Test
    void runPendingVenuDeLOutboxReveilleLaRemise() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId();
        FauxAgent fa = connecter(cree.agent().getNom(), cree.jeton());
        finDuBonjour(id, fa);
        Run run = runPending(jobAgent(id));

        // un autre réplique a vu le run devenir PENDING : ligne d'une autre origine, aucun client UI ici
        ecrireLigneRun(run, "PENDING");

        // bien avant le filet (désactivé : 1 h) et avant tout tick (moteur désactivé en test)
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, Duration.ofSeconds(3));
        assertThat(lancer.runId()).isEqualTo(run.getId());
        assertThat(runs.statutDe(run.getId())).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void runPendingLocalReveilleLaRemise() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId();
        FauxAgent fa = connecter(cree.agent().getNom(), cree.jeton());
        finDuBonjour(id, fa);
        Run run = runPending(jobAgent(id));

        publicateur.publier(EvenementTempsReel.run(run.getId(), "PENDING"));

        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, Duration.ofSeconds(3));
        assertThat(lancer.runId()).isEqualTo(run.getId());
    }

    @Test
    void unStatutAutreQuePendingOuUnRunNonAgentNeReveillePas() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId();
        FauxAgent fa = connecter(cree.agent().getNom(), cree.jeton());
        finDuBonjour(id, fa);
        Run pret = runPending(jobAgent(id));
        Run shell = runPending(jobShell());

        ecrireLigneRun(pret, "RUNNING");   // pas PENDING : aucun réveil
        ecrireLigneRun(shell, "PENDING");  // job SHELL : aucune recherche d'agent, aucun réveil

        // preuve d'absence : un événement marqueur (même chemin, lu après les précédents) est vu par l'abonné de test
        long marqueur = ecrireLigneRun(runPending(jobShell()), "PENDING");
        sonder("marqueur lu", () -> VUS.stream().anyMatch(e -> e.runId() != null && e.runId() == marqueur));
        TimeUnit.MILLISECONDS.sleep(300);
        assertThat(fa.recus()).noneMatch(m -> m instanceof MessageAgent.Lancer);
        assertThat(runs.statutDe(pret.getId())).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void unRunDUnAgentConnecteAilleursNeReveillePasCetteReplique() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId(); // jamais connecté ici
        clientUi(); // un client UI : l'outbox est lue
        Run run = runPending(jobAgent(id));

        long lu = ecrireLigneRun(run, "PENDING");
        sonder("ligne lue", () -> VUS.stream().anyMatch(e -> e.runId() != null && e.runId() == lu));
        TimeUnit.MILLISECONDS.sleep(300);
        assertThat(runs.statutDe(run.getId())).isEqualTo(RunStatus.PENDING);
    }

    /**
     * Rafale inter-répliques comme en production : une centaine de runs AGENT PENDING d'un agent connecté ici, une
     * ligne d'outbox PENDING par run écrite par une autre réplique, aucun navigateur. Tout est remis par le réveil
     * (le filet est à 1 h), et les métriques attribuent la remise à {@code signal_run}.
     */
    @Test
    void uneRafaleDeRunsPendingDeLOutboxEstRemiseSansAttendreLeFilet() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, 200, "test");
        Long id = cree.agent().getId();
        FauxAgent fa = connecter(cree.agent().getNom(), cree.jeton());
        finDuBonjour(id, fa);
        double avant = compteur("scheduler_agent_runs_remis_total", "declencheur", "signal_run");
        double lues = compteur("scheduler_outbox_lignes_lues_total", null, null);
        Job job = jobAgent(id);
        List<Run> prets = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            prets.add(runPending(job));
        }
        for (Run r : prets) {
            ecrireLigneRun(r, "PENDING");
        }

        for (int i = 0; i < 100; i++) {
            fa.attendre(MessageAgent.Lancer.class, Duration.ofSeconds(5));
        }
        assertThat(compteur("scheduler_agent_runs_remis_total", "declencheur", "signal_run") - avant)
                .as("runs remis par le réveil d'un événement").isEqualTo(100);
        assertThat(compteur("scheduler_outbox_lignes_lues_total", null, null) - lues)
                .as("lignes d'une autre réplique lues").isGreaterThanOrEqualTo(100);
    }

    /** Le passage par lot WAITING -> PENDING du moteur émet bien un RUN_UPDATED/PENDING par run changé. */
    @Test
    void lePassageParLotWaitingPendingEmetUnEvenementPendingParRun() throws Exception {
        Job job = jobShell();
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Run r = runPending(job);
            jdbc.update("update run set status = 'WAITING' where id = ?", r.getId());
            ids.add(r.getId());
        }
        VUS.clear();

        assertThat(runState.casRunLot(ids, RunStatus.WAITING, RunStatus.PENDING)).hasSize(5);

        sonder("5 événements PENDING émis", () -> VUS.stream()
                .filter(e -> e.runId() != null && ids.contains(e.runId()) && "PENDING".equals(e.statut())).count() == 5);
    }

    private double compteur(String nom, String cle, String valeur) {
        io.micrometer.core.instrument.search.Search recherche = meters.find(nom);
        if (cle != null) {
            recherche = recherche.tag(cle, valeur);
        }
        io.micrometer.core.instrument.Counter c = recherche.counter();
        return c == null ? 0 : c.count();
    }

    // ------------------------------------------------------------------ lecture de l'outbox sans client UI

    @Test
    void outboxLueSansClientUIQuandUnAgentEstConnecte() throws Exception {
        AgentService.AgentCree cree = agentService.creer(nomNeuf(), null, null, "test");
        Long id = cree.agent().getId();
        FauxAgent fa = connecter(cree.agent().getNom(), cree.jeton());
        finDuBonjour(id, fa);

        long avecAgent = ecrireLigneRun(runPending(jobShell()), "DONE_OK");
        sonder("lecture sans client UI avec un agent connecté",
                () -> VUS.stream().anyMatch(e -> e.runId() != null && e.runId() == avecAgent));

        // plus d'agent ni de client UI : plus de lecture
        SessionAgent s = registre.session(id).orElseThrow();
        fa.close();
        sonder("session terminée", s::estTerminee);
        TimeUnit.MILLISECONDS.sleep(400); // plusieurs périodes de lecture : le filigrane est réinitialisé
        VUS.clear();
        long sansClient = ecrireLigneRun(runPending(jobShell()), "DONE_OK");
        TimeUnit.MILLISECONDS.sleep(500);
        assertThat(VUS).noneMatch(e -> e.runId() != null && e.runId() == sansClient);
    }

    // ------------------------------------------------------------------ outils

    private static boolean aAgent(JsonNode trame, Long id) {
        return "AGENT_UPDATED".equals(trame.path("type").asText()) && trame.path("agentId").asLong(-1) == id;
    }

    private static String nomNeuf() {
        return "temps-reel-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
    }

    private ClientWs clientUi() throws Exception {
        ClientWs ui = ClientWs.connecter("ws://localhost:" + port + "/api/v1/ws/events");
        clientsOuverts.add(ui);
        assertThat(ui.suivante(5000).get("type").asText()).isEqualTo("HELLO");
        return ui;
    }

    private FauxAgent connecter(String nom, String jeton) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, jeton);
        agentsOuverts.add(fa);
        fa.direBonjour(nom, "1.0.0");
        return fa;
    }

    /** Le BONJOUR est traité jusqu'au bout (remise comprise) quand un BATTEMENT suivant l'est (ordre d'une session). */
    private void finDuBonjour(Long id, FauxAgent fa) throws Exception {
        sonder("agent connecté ici", () -> registre.estConnecteIci(id));
        Instant avant = agents.findById(id).orElseThrow().getDernierContact();
        long fin = System.nanoTime() + DELAI.toNanos();
        while (true) {
            fa.battre(0);
            long tour = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (System.nanoTime() < tour) {
                Instant contact = agents.findById(id).orElseThrow().getDernierContact();
                if (contact != null && !contact.equals(avant)) {
                    return;
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            if (System.nanoTime() > fin) {
                fail("BONJOUR non traité en " + DELAI);
            }
        }
    }

    /** Ligne d'outbox d'une autre origine : un RUN_UPDATED complet. Renvoie l'identifiant du run. */
    private long ecrireLigneRun(Run run, String statut) {
        Long production = run.getProduction().getId();
        Long chaine = run.getProduction().getChain().getId();
        jdbc.update("insert into realtime_event (origin, type, chain_id, production_id, run_id, status,"
                        + " environment_code, created_at) values (?, 'RUN_UPDATED', ?, ?, ?, ?, ?, ?)",
                AUTRE_REPLIQUE, chaine, production, run.getId(), statut,
                run.getProduction().getChain().getEnvironmentCode(), Timestamp.from(Instant.now()));
        return run.getId();
    }

    private Job jobAgent(Long agentId) {
        Job job = job(JobType.AGENT);
        job.setTaskPayload(PAYLOAD);
        job.setAgent(agents.findById(agentId).orElseThrow());
        return jobs.save(job);
    }

    private Job jobShell() {
        Job job = job(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobs.save(job);
    }

    private Job job(JobType type) {
        Application app = new Application();
        app.setCode("TR" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App temps réel agents");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-tr-" + SEQ.incrementAndGet());
        job.setType(type);
        job.setTimeoutSeconds(60);
        return job;
    }

    private Run runPending(Job job) {
        Chain chain = new Chain();
        chain.setApplication(JobsDeTest.applicationDe(chains, job));
        chain.setName("chaine-tr-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2034, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
    }

    private static void sonder(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + DELAI.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) {
                fail("Délai dépassé : " + quoi);
            }
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }
}
