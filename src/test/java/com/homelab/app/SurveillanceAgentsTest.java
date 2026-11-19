package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.EtatAgent;
import com.homelab.app.agent.MetriquesAgents;
import com.homelab.app.agent.SurveillanceAgents;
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
import com.homelab.app.scheduler.NotificationService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.TestPropertySource;
import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.EvenementTempsReel;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Supervision des agents : métriques par état (zéros compris) et alerte « hors ligne » une fois par coupure. */
@SpringBootTest
@TestPropertySource(properties = {
        "scheduler.notifications.retry-pause-ms=0",
        "scheduler.notifications.timeout-ms=1000"
})
class SurveillanceAgentsTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    /** Événements temps réel diffusés par cette réplique. */
    static final List<EvenementTempsReel> VUS = new CopyOnWriteArrayList<>();

    @TestConfiguration
    static class Capture {
        @Bean
        AbonneEvenements captureSurveillance() {
            return VUS::add;
        }
    }

    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired SurveillanceAgents surveillance;
    @Autowired NotificationService notifications;
    @Autowired SchedulerProperties properties;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired JdbcTemplate jdbc;

    private HttpServer server;
    private final List<String> recues = new CopyOnWriteArrayList<>();
    private String webhookAvant;

    @BeforeEach
    void demarrer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            recues.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        webhookAvant = properties.getNotifications().getWebhookUrl();
        properties.getNotifications().setWebhookUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
    }

    @AfterEach
    void arreter() {
        properties.getNotifications().setWebhookUrl(webhookAvant);
        server.stop(0);
    }

    private long evenementsAgent(Long id) {
        return VUS.stream().filter(e -> e.type() == EvenementTempsReel.Type.AGENT_UPDATED && id.equals(e.agentId()))
                .count();
    }

    /** Événements déjà reçus pour l'agent (sa création en publie un, diffusé de façon asynchrone). */
    private long base(Long id) throws Exception {
        Thread.sleep(400);
        return evenementsAgent(id);
    }

    private void attendreEvenements(Long id, long attendu) throws Exception {
        long limite = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (evenementsAgent(id) < attendu && System.nanoTime() < limite) {
            Thread.sleep(20);
        }
        assertThat(evenementsAgent(id)).isEqualTo(attendu);
    }

    @Test
    void uneCoupureSilencieusePublieAgentUpdatedUneSeuleFois() throws Exception {
        Long id = agentHorsLigne("silence", 0);
        jdbc.update("update agent set replique_connectee = 'r1', dernier_contact = ? where id = ?",
                Timestamp.from(Instant.now()), id);
        long base = base(id);
        surveiller2();
        // en ligne : rien à annoncer
        Thread.sleep(300);
        assertThat(evenementsAgent(id)).isEqualTo(base);

        // plus de contact depuis 60 s, sans fermeture de session, sans run : seule la coupure est annoncée
        jdbc.update("update agent set dernier_contact = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(60)), id);
        surveiller2();
        attendreEvenements(id, base + 1);
        surveiller2();
        Thread.sleep(300);
        assertThat(evenementsAgent(id)).isEqualTo(base + 1);
    }

    @Test
    void lAlertePublieAgentUpdated() throws Exception {
        // jamais vu en ligne par cette surveillance : seule la branche de l'alerte publie
        Long id = agentHorsLigne("alerte-evt", 600);
        runSur(id, RunStatus.RUNNING);
        long base = base(id);
        surveiller2();
        attendreEvenements(id, base + 1);
    }

    private void surveiller2() {
        surveillance.surveiller();
    }

    @Test
    void uneSeuleAlerteParCoupure() {
        Long id = agentHorsLigne("coupure", 600);
        String nom = agents.findById(id).orElseThrow().getNom();
        runSur(id, RunStatus.RUNNING);

        surveillance.surveiller();
        surveillance.surveiller();
        attendreNotifications();
        assertThat(alertesPour(nom)).hasSize(1);
        String corps = alertesPour(nom).get(0);
        assertThat(corps).contains("hors ligne").doesNotContain("jeton");
        String empreinte = jdbc.queryForObject("select jeton_empreinte from agent where id = ?", String.class, id);
        assertThat(corps).doesNotContain(empreinte);

        // retour en ligne : l'épisode est oublié ; une nouvelle coupure alerte à nouveau
        jdbc.update("update agent set replique_connectee = 'r1', dernier_contact = ? where id = ?",
                Timestamp.from(Instant.now()), id);
        surveillance.surveiller();
        jdbc.update("update agent set replique_connectee = null, dernier_contact = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(600)), id);
        surveillance.surveiller();
        attendreNotifications();
        assertThat(alertesPour(nom)).hasSize(2);
    }

    @Test
    void pasDAlertePourUnAgentDesactiveOuDesinstalle() {
        Long desactive = agentHorsLigne("desactive", 600);
        Long desinstalle = agentHorsLigne("desinstalle", 600);
        runSur(desactive, RunStatus.RUNNING);
        runSur(desinstalle, RunStatus.RUNNING);
        jdbc.update("update agent set actif_souhaite = false where id = ?", desactive);
        jdbc.update("update agent set desinstalle = true where id = ?", desinstalle);

        surveillance.surveiller();
        attendreNotifications();
        for (Long id : List.of(desactive, desinstalle)) {
            assertThat(alertesPour(agents.findById(id).orElseThrow().getNom())).isEmpty();
        }
    }

    @Test
    void pasDAlerteSansRunEnAttente() {
        Long sansRun = agentHorsLigne("sansrun", 600);
        Long runTermine = agentHorsLigne("termine", 600);
        runSur(runTermine, RunStatus.DONE_OK);
        // hors ligne depuis moins de 2 minutes, avec un run RUNNING : pas encore d'alerte
        Long recent = agentHorsLigne("recent", 60);
        runSur(recent, RunStatus.RUNNING);

        surveillance.surveiller();
        attendreNotifications();
        for (Long id : List.of(sansRun, runTermine, recent)) {
            assertThat(alertesPour(agents.findById(id).orElseThrow().getNom())).isEmpty();
        }
    }

    @Test
    void metriquesParEtatAvecZeros() {
        MeterRegistry registry = new SimpleMeterRegistry();
        MetriquesAgents metriques = new MetriquesAgents(registry, agents, runs, agentService);
        metriques.rafraichir();
        double avant = registry.get("scheduler_agents").tag("etat", "HORS_LIGNE").gauge().value();
        // toutes les valeurs de l'énumération existent, zéros compris
        for (EtatAgent etat : EtatAgent.values()) {
            assertThat(registry.get("scheduler_agents").tag("etat", etat.name()).gauge().value())
                    .isGreaterThanOrEqualTo(0);
        }

        Long id = agentHorsLigne("metrique", 600);
        runSur(id, RunStatus.RUNNING);
        runSur(id, RunStatus.RUNNING);
        metriques.rafraichir();
        String nom = agents.findById(id).orElseThrow().getNom();
        assertThat(registry.get("scheduler_agents").tag("etat", "HORS_LIGNE").gauge().value()).isEqualTo(avant + 1);
        assertThat(registry.get("scheduler_agent_runs_en_cours").tag("agent", nom).gauge().value()).isEqualTo(2);

        // les runs terminés ne comptent plus
        jdbc.update("update run set status = 'DONE_OK' where agent_id = ?", id);
        metriques.rafraichir();
        assertThat(registry.get("scheduler_agent_runs_en_cours").tag("agent", nom).gauge().value()).isEqualTo(0);
    }

    // ------------------------------------------------------------------ aides

    private void attendreNotifications() {
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
    }

    private List<String> alertesPour(String nom) {
        return recues.stream().filter(c -> c.contains("« " + nom + " »") || c.contains(nom)).toList();
    }

    /** Agent déjà connecté un jour (version annoncée), sans session, dernier contact il y a {@code secondes}. */
    private Long agentHorsLigne(String prefixe, int secondes) {
        String nom = prefixe + "-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Long id = agentService.creer(nom, null, null, "test").agent().getId();
        jdbc.update("update agent set version = '1.0.0', protocole = 1, replique_connectee = null, dernier_contact = ?"
                + " where id = ?", Timestamp.from(Instant.now().minusSeconds(secondes)), id);
        return id;
    }

    /** Run de statut donné, figé sur l'agent (RUNNING) ou visant l'agent via son job (PENDING). */
    private Run runSur(Long agentId, RunStatus statut) {
        Application app = new Application();
        app.setCode("SUR" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App surveillance");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-surv-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/bin/true\"}");
        job.setAgent(agents.findById(agentId).orElseThrow());
        job = jobs.save(job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-surv-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2034, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(0);
        r = runs.save(r);
        if (statut == RunStatus.RUNNING || statut == RunStatus.DONE_OK) {
            jdbc.update("update run set agent_id = ? where id = ?", agentId, r.getId());
        }
        return r;
    }
}
