package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.AlertService;
import com.homelab.app.scheduler.NotificationService;
import com.homelab.app.scheduler.NotificationService.AlertPayload;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunStateService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Alertes webhook : échec d'un run (règle de la chaîne, repli sur le webhook global, comportement
 * historique sans règle) et dépassement de durée détecté par le tick (une alerte au plus par run).
 * Pause entre tentatives nulle et délai par tentative réduit pour garder les tests rapides.
 */
@SpringBootTest
@TestPropertySource(properties = {
        "scheduler.notifications.retry-pause-ms=0",
        "scheduler.notifications.timeout-ms=1000"
})
class AlertServiceTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant DEBUT = Instant.parse("2026-03-01T10:00:00Z");

    @Autowired AlertService alertService;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired com.homelab.app.scheduler.OperatorService operatorService;
    @Autowired com.homelab.app.scheduler.Engine engine;
    @Autowired NotificationService notifications;
    @Autowired SchedulerProperties properties;
    @Autowired RunStateService runState;
    @Autowired AlertRuleRepository ruleRepository;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;

    private HttpServer server;
    private String base;
    /** Requêtes reçues : "chemin|corps". */
    private final List<String> recues = new CopyOnWriteArrayList<>();
    /** Nombre de réponses 500 à renvoyer avant de répondre 200. */
    private final AtomicInteger echecsAvantSucces = new AtomicInteger();
    /** Bloque le gestionnaire « /muet » (webhook qui accepte la connexion sans jamais répondre). */
    private final CountDownLatch liberation = new CountDownLatch(1);

    @BeforeEach
    void demarrer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/", exchange -> {
            String corps = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            recues.add(exchange.getRequestURI().getPath() + "|" + corps);
            if (exchange.getRequestURI().getPath().startsWith("/muet")) {
                try {
                    liberation.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            int code = echecsAvantSucces.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0 ? 500 : 200;
            exchange.sendResponseHeaders(code, -1);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void arreter() {
        liberation.countDown();
        properties.getNotifications().setWebhookUrl("");
        notifications.attendreFileVide(Duration.ofSeconds(10));
        server.stop(0);
    }

    // ---- Échec ----

    @Test
    void alerteSurEchec() throws Exception {
        Chain chain = nouvelleChaine();
        regle(chain, true, false, base + "/regle");
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);

        runState.markTerminal(run, RunStatus.DONE_KO, 3, null, "boom");

        List<String> recu = attendre(1);
        assertThat(recu.get(0)).startsWith("/regle|");
        JsonNode corps = MAPPER.readTree(recu.get(0).substring("/regle|".length()));
        List<String> champs = new ArrayList<>();
        corps.fieldNames().forEachRemaining(champs::add);
        assertThat(champs).containsExactly("chaine", "production", "run", "etat", "message", "date");
        assertThat(corps.get("chaine").asText()).isEqualTo(chain.getName());
        assertThat(corps.get("production").asLong()).isEqualTo(run.getProduction().getId());
        assertThat(corps.get("run").asLong()).isEqualTo(run.getId());
        assertThat(corps.get("etat").asText()).isEqualTo("DONE_KO");
        assertThat(corps.get("message").asText()).contains("Échec").contains(run.getJob().getName()).contains("3");
        assertThat(Instant.parse(corps.get("date").asText())).isNotNull();
    }

    @Test
    void repliSurWebhookGlobal() throws Exception {
        properties.getNotifications().setWebhookUrl(base + "/global");
        Chain chain = nouvelleChaine();
        regle(chain, true, false, "  ");
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);

        runState.markTerminal(run, RunStatus.DONE_KO, 1, null, null);

        List<String> recu = attendre(1);
        assertThat(recu.get(0)).startsWith("/global|");
        JsonNode corps = MAPPER.readTree(recu.get(0).substring("/global|".length()));
        assertThat(corps.get("run").asLong()).isEqualTo(run.getId());
        assertThat(corps.get("etat").asText()).isEqualTo("DONE_KO");
    }

    @Test
    void regleSansOnFailureNEnvoieRien() {
        properties.getNotifications().setWebhookUrl(base + "/global");
        Chain chain = nouvelleChaine();
        regle(chain, false, true, base + "/regle");
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);

        runState.markTerminal(run, RunStatus.DONE_KO, 1, null, null);

        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).as("la règle n'active pas les alertes d'échec").isEmpty();
    }

    @Test
    void chaineSansRegleComportementHistorique() throws Exception {
        properties.getNotifications().setWebhookUrl(base + "/global");
        Chain chain = nouvelleChaine();
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);

        runState.markTerminal(run, RunStatus.DONE_KO, 7, null, null);

        List<String> recu = attendre(1);
        assertThat(recu.get(0)).startsWith("/global|");
        JsonNode corps = MAPPER.readTree(recu.get(0).substring("/global|".length()));
        // texte historique conservé, enrichi des champs structurés
        assertThat(corps.get("text").asText()).contains("[ORDONNANCEUR] Échec").contains("exit 7");
        assertThat(corps.get("run").asLong()).isEqualTo(run.getId());
        assertThat(corps.get("etat").asText()).isEqualTo("DONE_KO");
    }

    @Test
    void chaineSansRegleNiWebhookGlobalNEnvoieRien() {
        Chain chain = nouvelleChaine();
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);

        runState.markTerminal(run, RunStatus.DONE_KO, 1, null, null);

        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).isEmpty();
    }

    @Test
    void echecDeProductionPorteLeCorpsStructure() throws Exception {
        properties.getNotifications().setWebhookUrl(base + "/global");
        Chain chain = nouvelleChaine();
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);
        Production prod = run.getProduction(); // entité encore RUNNING : le statut final est passé à part

        alertService.productionFailed(prod, ProductionStatus.DONE_KO);

        List<String> recu = attendre(1);
        JsonNode corps = MAPPER.readTree(recu.get(0).substring("/global|".length()));
        assertThat(corps.get("chaine").asText()).isEqualTo(chain.getName());
        assertThat(corps.get("production").asLong()).isEqualTo(prod.getId());
        assertThat(corps.get("etat").asText()).isEqualTo("DONE_KO");
        assertThat(corps.get("message").asText()).contains("Production " + prod.getId());
    }

    // ---- Échec de production clos par une action opérateur (avancement après commit) ----

    @Test
    void arretDuDernierRunAlerteLEchecDeProduction() throws Exception {
        Chain chain = nouvelleChaine();
        regle(chain, true, false, base + "/regle");
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);
        Long prodId = run.getProduction().getId();

        operatorService.abortRun(run.getId(), "alice");

        assertThat(productionRepository.findById(prodId).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.DONE_KO);
        assertThat(attendreProduction(prodId, 1)).as("une alerte d'échec de production via la règle")
                .hasSize(1).allMatch(r -> r.startsWith("/regle|"));
    }

    @Test
    void arretDuDernierRunSansRegleNotifieLeWebhookGlobal() throws Exception {
        properties.getNotifications().setWebhookUrl(base + "/global");
        Chain chain = nouvelleChaine();
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);
        Long prodId = run.getProduction().getId();

        operatorService.abortRun(run.getId(), "alice");

        assertThat(productionRepository.findById(prodId).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.DONE_KO);
        List<String> recu = attendreProduction(prodId, 1);
        assertThat(recu).as("notification historique de la production").hasSize(1);
        assertThat(recu.get(0)).startsWith("/global|").contains("[ORDONNANCEUR]");
    }

    @Test
    void forcageQuiClotLaProductionEnEchecAlerte() throws Exception {
        Chain chain = nouvelleChaine();
        regle(chain, true, false, base + "/regle");
        Job job = nouveauJob(chain.getApplication());
        Run a = runEnCours(chain, job, DEBUT);
        Production prod = a.getProduction();
        a.setStatus(RunStatus.DONE_KO);
        a.setEndedAt(DEBUT.plusSeconds(5));
        runRepository.save(a);
        Run b = new Run();
        b.setProduction(prod);
        b.setJob(job);
        b.setStatus(RunStatus.DONE_KO);
        b.setAttempt(1);
        b.setStartedAt(DEBUT);
        b.setEndedAt(DEBUT.plusSeconds(5));
        runRepository.save(b);

        operatorService.forceOk(a.getId(), "alice");

        assertThat(productionRepository.findById(prod.getId()).orElseThrow().getStatus())
                .as("B reste en échec : la production se clôt DONE_KO").isEqualTo(ProductionStatus.DONE_KO);
        assertThat(attendreProduction(prod.getId(), 1)).hasSize(1).allMatch(r -> r.startsWith("/regle|"));
    }

    @Test
    void relanceSansExecuteurAlerteLeRunEtLaProduction() throws Exception {
        // K8S_JOB sans exécuteur (scheduler.k8s.enabled absent) : la relance passe DONE_KO dans
        // l'avancement après commit ; l'alerte du run (markTerminal, REQUIRES_NEW) et celle de la
        // production doivent toutes deux partir
        Chain chain = nouvelleChaine();
        regle(chain, true, false, base + "/regle");
        Job job = nouveauJob(chain.getApplication());
        job.setType(JobType.K8S_JOB);
        job = jobRepository.save(job);
        Run source = runEnCours(chain, job, DEBUT);
        source.setStatus(RunStatus.DONE_KO);
        source.setEndedAt(DEBUT.plusSeconds(1));
        runRepository.save(source);
        Long prodId = source.getProduction().getId();

        Run relance = operatorService.rerunRun(source.getId(), "alice");

        assertThat(runRepository.findById(relance.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(productionRepository.findById(prodId).orElseThrow().getStatus()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(attendreProduction(prodId, 1)).as("alerte de production").hasSize(1);
        assertThat(recues).as("alerte du run relancé")
                .anyMatch(r -> r.startsWith("/regle|") && r.contains("\"run\":" + relance.getId()));
    }

    /**
     * Attend au moins {@code n} requêtes concernant la production (10 s max), laisse la file se vider
     * puis renvoie ces requêtes (la base H2 est partagée : d'autres productions peuvent notifier).
     */
    private List<String> attendreProduction(Long prodId, int n) throws Exception {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (pourProduction(prodId).size() < n && System.nanoTime() < limite) {
            Thread.sleep(20);
        }
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        return pourProduction(prodId);
    }

    private List<String> pourProduction(Long prodId) throws Exception {
        List<String> res = new ArrayList<>();
        for (String r : recues) {
            JsonNode corps = MAPPER.readTree(r.substring(r.indexOf('|') + 1));
            if (corps.has("production") && corps.get("production").asLong() == prodId && corps.path("run").asLong() == 0L) {
                res.add(r);
            }
        }
        return res;
    }

    // ---- Envoi ----

    @Test
    void troisTentativesPuisSucces() {
        echecsAvantSucces.set(2);
        notifications.send(base + "/essais", payload());

        assertThat(attendre(3)).allMatch(r -> r.startsWith("/essais|"));
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).as("le 3e essai réussit : pas de 4e").hasSize(3);
    }

    @Test
    void auPlusTroisTentatives() {
        echecsAvantSucces.set(100);
        notifications.send(base + "/toujours-ko", payload());

        attendre(3);
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).hasSize(3);
    }

    @Test
    void valeursParDefautDeLEnvoi() {
        SchedulerProperties.Notifications defauts = new SchedulerProperties().getNotifications();
        assertThat(defauts.getTimeoutMs()).isEqualTo(5000);
        assertThat(defauts.getRetryPauseMs()).isEqualTo(500);
        assertThat(NotificationService.TENTATIVES).isEqualTo(3);
    }

    @Test
    void envoiNeLeveJamaisDExceptionMemeSurUrlInvalide() {
        assertThatCode(() -> notifications.send("pas une url ::", payload())).doesNotThrowAnyException();
        assertThatCode(() -> notifications.send(null, payload())).doesNotThrowAnyException();
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
    }

    // ---- Dépassement ----

    @Test
    void unSeulEnvoiParDepassement() throws Exception {
        Chain chain = nouvelleChaine();
        regle(chain, false, true, base + "/depassement");
        Job job = nouveauJob(chain.getApplication());
        historique(job, 3, 10_000); // durée prévue 10 s, facteur 2 -> seuil 20 s
        Run run = runEnCours(chain, job, DEBUT);

        alertService.checkOverruns(DEBUT.plusSeconds(15));
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).as("sous le seuil").isEmpty();

        alertService.checkOverruns(DEBUT.plusSeconds(25));
        alertService.checkOverruns(DEBUT.plusSeconds(26));

        List<String> recu = attendre(1);
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).hasSize(1);
        JsonNode corps = MAPPER.readTree(recu.get(0).substring("/depassement|".length()));
        assertThat(corps.get("run").asLong()).isEqualTo(run.getId());
        assertThat(corps.get("etat").asText()).isEqualTo("RUNNING");
        assertThat(corps.get("message").asText())
                .isEqualTo("Dépassement de durée : 25 s écoulées pour une durée prévue de 10 s (facteur 2.0)");
        assertThat(runRepository.findById(run.getId()).orElseThrow().isOverrunAlerted()).isTrue();
    }

    @Test
    void leTickDetecteLeDepassement() throws Exception {
        Chain chain = nouvelleChaine();
        regle(chain, false, true, base + "/tick");
        Job job = nouveauJob(chain.getApplication());
        historique(job, 3, 10_000);
        Run run = runEnCours(chain, job, Instant.now().minusSeconds(120));

        engine.tick();

        List<String> recu = attendre(1);
        assertThat(recu.get(0)).startsWith("/tick|");
        JsonNode corps = MAPPER.readTree(recu.get(0).substring("/tick|".length()));
        assertThat(corps.get("run").asLong()).isEqualTo(run.getId());
        assertThat(corps.get("message").asText()).startsWith("Dépassement de durée");
    }

    @Test
    void pasDAlerteSansHistorique() {
        Chain chain = nouvelleChaine();
        regle(chain, false, true, base + "/depassement");
        Job job = nouveauJob(chain.getApplication());
        historique(job, 2, 10_000); // 2 échantillons : pas de durée prévue
        Run run = runEnCours(chain, job, DEBUT);

        alertService.checkOverruns(DEBUT.plusSeconds(3600));

        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).isEmpty();
        assertThat(runRepository.findById(run.getId()).orElseThrow().isOverrunAlerted()).isFalse();
    }

    @Test
    void pasDAlerteSiDureePrevueNulle() {
        Chain chain = nouvelleChaine();
        regle(chain, false, true, base + "/depassement");
        Job job = nouveauJob(chain.getApplication());
        historique(job, 3, 100); // 0,1 s arrondi à 0 s
        Run run = runEnCours(chain, job, DEBUT);

        alertService.checkOverruns(DEBUT.plusSeconds(3600));

        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).isEmpty();
        assertThat(runRepository.findById(run.getId()).orElseThrow().isOverrunAlerted()).isFalse();
    }

    @Test
    void pasDAlerteSansOnOverrun() {
        Chain chain = nouvelleChaine();
        regle(chain, true, false, base + "/depassement");
        Job job = nouveauJob(chain.getApplication());
        historique(job, 3, 10_000);
        runEnCours(chain, job, DEBUT);

        alertService.checkOverruns(DEBUT.plusSeconds(3600));

        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).isEmpty();
    }

    @Test
    void facteurDeLaRegleRespecte() {
        Chain chain = nouvelleChaine();
        AlertRule r = regle(chain, false, true, base + "/depassement");
        r.setOverrunFactor(new BigDecimal("3.5"));
        ruleRepository.save(r);
        Job job = nouveauJob(chain.getApplication());
        historique(job, 3, 10_000); // seuil 35 s
        runEnCours(chain, job, DEBUT);

        alertService.checkOverruns(DEBUT.plusSeconds(35));
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(10))).isTrue();
        assertThat(recues).as("35 s n'excède pas 35 s").isEmpty();

        alertService.checkOverruns(DEBUT.plusSeconds(36));
        assertThat(attendre(1).get(0)).contains("facteur 3.5");
    }

    @Test
    void webhookInjoignableNeBloquePasLeTick() throws Exception {
        int portFerme;
        try (ServerSocket s = new ServerSocket(0)) {
            portFerme = s.getLocalPort();
        }
        String[] webhooks = {
                "http://127.0.0.1:" + portFerme + "/ferme",   // connexion refusée
                "http://10.255.255.1:9/injoignable",          // adresse non routable
                base + "/muet"                                // accepte la connexion, ne répond jamais
        };
        List<Run> runs = new ArrayList<>();
        for (String webhook : webhooks) {
            Chain chain = nouvelleChaine();
            regle(chain, false, true, webhook);
            Job job = nouveauJob(chain.getApplication());
            historique(job, 3, 1_000);
            runs.add(runEnCours(chain, job, DEBUT));
        }

        long t0 = System.nanoTime();
        assertThatCode(() -> alertService.checkOverruns(DEBUT.plusSeconds(60))).doesNotThrowAnyException();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(ms).as("checkOverruns ne doit pas attendre le webhook").isLessThan(2_000);

        for (Run run : runs) {
            assertThat(runRepository.findById(run.getId()).orElseThrow().isOverrunAlerted()).isTrue();
        }
        // le webhook muet reçoit ses 3 tentatives, chacune coupée par le délai par tentative
        assertThat(attendre(3)).allMatch(r -> r.startsWith("/muet|"));
        assertThat(notifications.attendreFileVide(Duration.ofSeconds(15))).isTrue();
        assertThat(recues).hasSize(3);
    }

    @Test
    void reservationRefuseeSurRunQuiNEstPlusEnCours() {
        // un run terminé entre la lecture des RUNNING et la réservation n'est pas alerté
        Chain chain = nouvelleChaine();
        Run run = runEnCours(chain, nouveauJob(chain.getApplication()), DEBUT);
        run.setStatus(RunStatus.DONE_OK);
        run.setEndedAt(DEBUT.plusSeconds(30));
        runRepository.save(run);

        assertThat(tx.<Integer>execute(s -> runRepository.claimOverrunAlert(run.getId()))).isZero();
        assertThat(runRepository.findById(run.getId()).orElseThrow().isOverrunAlerted()).isFalse();
    }

    @Test
    void repriseEtReouvertureRearmentLAlerteDeDepassement() {
        Chain chain = nouvelleChaine();
        Job job = nouveauJob(chain.getApplication());
        Run enEchec = runEnCours(chain, job, DEBUT);
        Run saute = runEnCours(chain, job, DEBUT);
        for (Run r : List.of(enEchec, saute)) {
            assertThat(tx.<Integer>execute(s -> runRepository.claimOverrunAlert(r.getId()))).isEqualTo(1);
        }
        Run ko = runRepository.findById(enEchec.getId()).orElseThrow();
        ko.setStatus(RunStatus.DONE_KO);
        runRepository.save(ko);
        Run sk = runRepository.findById(saute.getId()).orElseThrow();
        sk.setStatus(RunStatus.SKIPPED);
        runRepository.save(sk);

        tx.executeWithoutResult(s -> runRepository.resetSkippedForResume(
                saute.getProduction().getId(), RunStatus.SKIPPED, RunStatus.WAITING));
        assertThat(runRepository.findById(saute.getId()).orElseThrow().isOverrunAlerted()).isFalse();

        tx.executeWithoutResult(s -> runRepository.resetForResume(
                enEchec.getProduction().getId(), List.of(RunStatus.DONE_KO), RunStatus.WAITING));
        Run repris = runRepository.findById(enEchec.getId()).orElseThrow();
        assertThat(repris.getStatus()).isEqualTo(RunStatus.WAITING);
        assertThat(repris.isOverrunAlerted()).isFalse();
    }

    // ---- Outils ----

    private AlertPayload payload() {
        return new AlertPayload("chaine-test", 1L, 2L, "DONE_KO", "test", Instant.now());
    }

    /** Attend au moins {@code n} requêtes reçues (10 s max) et renvoie la liste. */
    private List<String> attendre(int n) {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (recues.size() < n && System.nanoTime() < limite) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(recues).as("requêtes reçues par le webhook").hasSizeGreaterThanOrEqualTo(n);
        return recues;
    }

    private Chain nouvelleChaine() {
        String code = "ALERT-" + SEQ.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        return chainRepository.save(chain);
    }

    private Job nouveauJob(Application app) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode() + "-" + SEQ.incrementAndGet());
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        return jobRepository.save(job);
    }

    private AlertRule regle(Chain chain, boolean onFailure, boolean onOverrun, String webhook) {
        AlertRule r = new AlertRule();
        r.setChainId(chain.getId());
        r.setOnFailure(onFailure);
        r.setOnOverrun(onOverrun);
        r.setOverrunFactor(new BigDecimal("2.0"));
        r.setWebhookUrl(webhook);
        return ruleRepository.save(r);
    }

    private Production production(Chain chain) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.of(2026, 3, 1).plusDays(SEQ.incrementAndGet()));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(DEBUT);
        return productionRepository.save(prod);
    }

    /** {@code n} runs DONE_OK du job, d'une durée de {@code dureeMs}, dans une chaîne à part. */
    private void historique(Job job, int n, long dureeMs) {
        Chain autre = new Chain();
        autre.setApplication(JobsDeTest.applicationDe(chainRepository, job));
        autre.setName("historique-" + SEQ.incrementAndGet());
        autre = chainRepository.save(autre);
        for (int i = 0; i < n; i++) {
            Instant debut = DEBUT.minusSeconds(86_400L * (i + 1));
            Run r = new Run();
            r.setProduction(production(autre));
            r.setJob(job);
            r.setStatus(RunStatus.DONE_OK);
            r.setAttempt(1);
            r.setStartedAt(debut);
            r.setEndedAt(debut.plusMillis(dureeMs));
            runRepository.save(r);
        }
    }

    private Run runEnCours(Chain chain, Job job, Instant debut) {
        Run r = new Run();
        r.setProduction(production(chain));
        r.setJob(job);
        r.setStatus(RunStatus.RUNNING);
        r.setAttempt(1);
        r.setStartedAt(debut);
        return runRepository.save(r);
    }
}
