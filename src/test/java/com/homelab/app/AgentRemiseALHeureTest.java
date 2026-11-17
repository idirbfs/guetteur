package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.CacheLancers;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.ProductionsAnticipees;
import com.homelab.app.scheduler.VariableService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

/**
 * Remise à l'heure des runs AGENT de tête, sans moteur ni outbox (le moteur est désactivé dans ce profil de test : seul le
 * réveil local de la réplique qui tient la session de l'agent peut remettre les runs), et LANCER préparés à l'avance.
 * Horloge réelle ; les créneaux sont à quelques secondes dans le futur, chaque attente est un sondage borné.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"scheduler.agents.relecture-ms=3600000", "scheduler.agents.preparation-scan-ms=100",
                "scheduler.creneaux.anticipation-ms=10000"})
class AgentRemiseALHeureTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String PAYLOAD = "{\"script\": \"/opt/scripts/nuit.sh\", \"args\": [\"--complet\", \"un deux\"]}";

    @LocalServerPort int port;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired RemiseDesRuns remise;
    @Autowired CacheLancers cache;
    @Autowired VariableService variablesService;
    @Autowired VariableRepository variables;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired ProductionsAnticipees anticipees;
    @Autowired MeterRegistry metriques;
    @Autowired EntityManagerFactory emf;
    @Autowired JdbcTemplate jdbc;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
        cache.vider();
    }

    // ------------------------------------------------------------------ remise à l'heure

    @Test
    void lesTetesSontRemisesApresLHeureSansMoteurNiOutboxAvecDesLancerPreparesIdentiques() throws Exception {
        Decl a = declarer(50);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a, PAYLOAD, 120, null);
        Instant t = Instant.now().plusMillis(2500);
        List<Run> tetes = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Run r = tete(job, t);
            // variables propres à la chaîne et à l'application : le LANCER préparé doit les contenir
            variable(VariableScope.CHAIN, r.getProduction().getChain().getId(), "VAR_CHAINE", "valeur-" + i, i % 2 == 0);
            tetes.add(r);
        }
        variable(VariableScope.APPLICATION, job.getApplication().getId(), "VAR_APP", "app", false);
        double utilisesAvant = compteur("utilise");

        // préparation pendant la fenêtre d'anticipation : le cache se remplit avant T
        sonder("LANCER préparés", () -> cache.taille() >= 6);
        for (Run r : tetes) {
            assertThat(statut(r)).as("rien avant l'heure").isEqualTo(RunStatus.WAITING);
        }
        assertThat(fa.recus().stream().filter(m -> m instanceof MessageAgent.Lancer)).isEmpty();

        // LANCER reçus dans les 500 ms qui suivent T
        List<MessageAgent.Lancer> recus = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            recus.add(fa.attendre(MessageAgent.Lancer.class, DELAI));
            if (i == 0) {
                assertThat(Instant.now()).as("jamais avant l'heure").isAfterOrEqualTo(t);
            }
        }
        Duration retard = Duration.between(t, Instant.now());
        System.out.println("MESURE remise à l'heure : 6 LANCER reçus " + retard.toMillis() + " ms après T");
        assertThat(retard).isLessThan(Duration.ofMillis(500));

        for (MessageAgent.Lancer l : recus) {
            Run run = runs.findById(l.runId()).orElseThrow();
            assertThat(run.getStatus()).isEqualTo(RunStatus.RUNNING);
            assertThat(run.getAgentId()).isEqualTo(a.id());
            assertThat(run.getLancementId()).isEqualTo(l.lancementId());
            assertThat(run.getAttempt()).isEqualTo(1);
            // la production passe RUNNING juste après l'envoi (comme le fait le moteur en fin de passe)
            sonder("production démarrée avec sa tête",
                    () -> productions.findById(run.getProduction().getId()).orElseThrow().getStatus() == ProductionStatus.RUNNING);
            // équivalence stricte avec le chemin normal (même lancer construit à partir des variables résolues une par une)
            MessageAgent.Lancer normal = remise.lancer(run, l.lancementId(), variablesService.resolve(run));
            assertThat(l).isEqualTo(normal);
        }
        assertThat(compteur("utilise") - utilisesAvant).isEqualTo(6);
        assertThat(recus.stream().map(MessageAgent.Lancer::lancementId).distinct()).hasSize(6);
    }

    @Test
    void uneProductionAnnuleeAvantLHeureNEstJamaisRemise() throws Exception {
        Decl a = declarer(50);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a, PAYLOAD, 120, null);
        Instant t = Instant.now().plusMillis(2500);
        Run annulee = tete(job, t);
        Run gardee = tete(job, t);
        sonder("LANCER préparés", () -> cache.taille() >= 2);

        anticipees.annulerPourChaine(annulee.getProduction().getChain().getId());
        assertThat(runs.findById(annulee.getId())).as("production anticipée supprimée").isEmpty();

        MessageAgent.Lancer l = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(l.runId()).isEqualTo(gardee.getId());
        assertThat(lancersEnAttente(a, fa)).extracting(m -> ((MessageAgent.Lancer) m).runId())
                .as("le run annulé n'a jamais été envoyé").doesNotContain(annulee.getId());
    }

    @Test
    void unChangementDeVariableDeChaineOuDApplicationOuDeVersionInvalideLeLancerPrepare() throws Exception {
        Decl a = declarer(50);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a, PAYLOAD, 120, null);
        Instant t = Instant.now().plusMillis(3500);
        Run rChaine = tete(job, t);
        Run rApp = tete(job, t);
        Run rVersion = tete(job, t);
        Run rJob = tete(job, t);
        Variable vChaine = variable(VariableScope.CHAIN, rChaine.getProduction().getChain().getId(), "X", "ancienne", false);
        Variable vApp = variable(VariableScope.APPLICATION, job.getApplication().getId(), "Y", "ancienne", false);
        sonder("LANCER préparés", () -> cache.taille() >= 4);
        double invalidesAvant = compteur("invalide");

        // variable de chaîne modifiée (entité : compteur de modification), variable d'application modifiée
        vChaine.setValue("nouvelle");
        variables.saveAndFlush(vChaine);
        vApp.setValue("nouvelle-app");
        variables.saveAndFlush(vApp);
        // version de la chaîne changée par une autre réplique (publication) sans suppression de la production
        jdbc.update("update chain set version = version + 1 where id = ?", rVersion.getProduction().getChain().getId());
        // job modifié (script)
        jdbc.update("update job set task_payload = ? where id = ?",
                "{\"script\": \"/opt/scripts/autre.sh\"}", job.getId());

        Map<Long, MessageAgent.Lancer> recus = new java.util.HashMap<>();
        for (int i = 0; i < 4; i++) {
            MessageAgent.Lancer l = fa.attendre(MessageAgent.Lancer.class, DELAI);
            recus.put(l.runId(), l);
        }
        assertThat(recus.get(rChaine.getId()).variables()).containsEntry("X", "nouvelle").containsEntry("Y", "nouvelle-app");
        assertThat(recus.get(rApp.getId()).variables()).containsEntry("Y", "nouvelle-app");
        for (MessageAgent.Lancer l : recus.values()) {
            assertThat(l.script()).as("le job modifié est relu").isEqualTo("/opt/scripts/autre.sh");
        }
        assertThat(compteur("invalide") - invalidesAvant).as("aucun LANCER périmé n'est utilisé").isEqualTo(4);
        assertThat(recus.get(rVersion.getId())).isNotNull();
        assertThat(recus.get(rJob.getId())).isNotNull();
    }

    @Test
    void uneEtapeAvecJetonDeRessourceUnHoldUneDependanceOuUnePrioriteGardentLeCheminNormal() throws Exception {
        Decl a = declarer(50);
        FauxAgent fa = connecter(a);
        Job job = jobAgent(a, PAYLOAD, 120, null);
        Job jobRessource = jobAgent(a, PAYLOAD, 120, null);
        Job jobPrioritaire = jobAgent(a, PAYLOAD, 120, null);
        jobPrioritaire.setPriorite(5);
        jobs.save(jobPrioritaire);
        Instant t = Instant.now().plusMillis(2500);
        Run normale = tete(job, t);
        Run avecRessource = tete(jobRessource, t);
        Long env = avecRessource.getProduction().getChain().getEnvironment().getId();
        jdbc.update("insert into ressource (environment_id, name, type, capacite, ttl_secondes, created_at, updated_at)"
                + " values (?, ?, 'MUTEX', 1, 3600, current_timestamp, current_timestamp)", env, "res-" + SEQ.incrementAndGet());
        Long ressource = jdbc.queryForObject("select max(id) from ressource", Long.class);
        jdbc.update("insert into job_ressource (job_id, ressource_id, quantite) values (?, ?, 1)", jobRessource.getId(), ressource);
        Run enHold = tete(job, t);
        jdbc.update("update run set status = 'HELD' where id = ?", enHold.getId());
        Run prioritaire = tete(jobPrioritaire, t);
        // étape aval : dépend d'une étape de tête de sa chaîne
        Run amont = tete(job, t);
        Run aval = runAval(amont, job);

        MessageAgent.Lancer l = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(l.runId()).isIn(normale.getId(), amont.getId());
        sonder("les deux têtes ordinaires remises", () -> statut(normale) == RunStatus.RUNNING && statut(amont) == RunStatus.RUNNING);
        // laisse passer des tours de balayage et de relecture : les autres runs ne partent pas
        TimeUnit.MILLISECONDS.sleep(400);
        remise.relire();
        assertThat(statut(avecRessource)).as("jeton non acquis par le moteur").isEqualTo(RunStatus.WAITING);
        assertThat(statut(enHold)).isEqualTo(RunStatus.HELD);
        assertThat(statut(prioritaire)).as("priorité : chemin du moteur").isEqualTo(RunStatus.WAITING);
        assertThat(statut(aval)).as("dépendance amont : chemin du moteur").isEqualTo(RunStatus.WAITING);
        assertThat(lancersEnAttente(a, fa).size() + 1).isEqualTo(2);
    }

    // ------------------------------------------------------------------ résolution groupée

    @Test
    void resolveLotFaitUnNombreConstantDeRequetesPourDesCentainesDeProductions() throws Exception {
        Decl a = declarer(300);
        List<Run> deuxCents = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            Job j = jobAgent(a, PAYLOAD, 60, null); // application distincte par run : le pire cas pour la lecture groupée
            Run r = tete(j, Instant.now().plusSeconds(3600));
            variable(VariableScope.CHAIN, r.getProduction().getChain().getId(), "V" + i, "v" + i, false);
            variable(VariableScope.APPLICATION, j.getApplication().getId(), "APP", "a" + i, false);
            jdbc.update("insert into production_variable (production_id, run_id, name, var_value) values (?, null, 'ENTREE', ?)",
                    r.getProduction().getId(), "e" + i);
            deuxCents.add(r);
        }
        List<Run> vingt = deuxCents.subList(0, 20);
        List<Run> charges200 = chargerAvecGraphe(deuxCents);
        List<Run> charges20 = chargerAvecGraphe(vingt);
        org.hibernate.stat.Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);

        long q0 = stats.getPrepareStatementCount();
        long t0 = System.nanoTime();
        Map<Long, Map<String, String>> lot20 = variablesService.resolveLot(charges20);
        long q20 = stats.getPrepareStatementCount() - q0;
        long q1 = stats.getPrepareStatementCount();
        long t1 = System.nanoTime();
        Map<Long, Map<String, String>> lot200 = variablesService.resolveLot(charges200);
        long q200 = stats.getPrepareStatementCount() - q1;
        long t2 = System.nanoTime();
        Map<Long, Map<String, String>> unitaire = new java.util.HashMap<>();
        long q2 = stats.getPrepareStatementCount();
        for (Run r : charges200) {
            unitaire.put(r.getId(), variablesService.resolve(r));
        }
        long qUnitaire = stats.getPrepareStatementCount() - q2;
        long t3 = System.nanoTime();
        System.out.println("MESURE resolveLot : 20 runs " + q20 + " requêtes (" + (t1 - t0) / 1_000_000 + " ms), 200 runs de 200 productions "
                + q200 + " requêtes (" + (t2 - t1) / 1_000_000 + " ms) ; run par run : " + qUnitaire + " requêtes ("
                + (t3 - t2) / 1_000_000 + " ms) ; ancien resolveLot : une lecture par application, chaîne et production (>= 800)");
        assertThat(q200).as("nombre de requêtes constant").isEqualTo(q20).isLessThanOrEqualTo(4);
        assertThat(lot200).isEqualTo(unitaire);
        assertThat(lot20.keySet()).hasSize(20);
        assertThat(lot200.get(deuxCents.get(7).getId())).containsEntry("ENTREE", "e7").containsEntry("V7", "v7")
                .containsEntry("APP", "a7");
    }

    // ------------------------------------------------------------------ outils

    private record Decl(Long id, String nom, String jeton) {
    }

    private Decl declarer(Integer runsMax) {
        String nom = "alheure-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, runsMax, "test");
        return new Decl(cree.agent().getId(), nom, cree.jeton());
    }

    private FauxAgent connecter(Decl a) throws Exception {
        FauxAgent fa = FauxAgent.connecter(port, a.jeton());
        ouverts.add(fa);
        fa.direBonjour(a.nom(), "1.0.0");
        sonder("agent connecté ici", () -> registre.estConnecteIci(a.id()));
        // BONJOUR traité (remise comprise) avant que le test crée ses runs : un battement traité le prouve
        Instant avant = agents.findById(a.id()).orElseThrow().getDernierContact();
        sonder("BONJOUR traité", () -> {
            try {
                fa.battre(0);
            } catch (Exception e) {
                return false;
            }
            Instant c = agents.findById(a.id()).orElseThrow().getDernierContact();
            return c != null && !c.equals(avant);
        });
        return fa;
    }

    private Job jobAgent(Decl a, String payload, Integer timeout, Integer priorite) {
        Application app = new Application();
        app.setCode("ALH" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App remise à l'heure");
        app = applications.save(app);
        Job job = new Job();
        job.setApplication(app);
        job.setName("job-alheure-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload(payload);
        if (timeout != null) {
            job.setTimeoutSeconds(timeout);
        }
        job.setAgent(agents.findById(a.id()).orElseThrow());
        return jobs.save(job);
    }

    /** Étape de tête WAITING d'une production anticipée (PENDING, créneau {@code t}) : une chaîne par appel. */
    private Run tete(Job job, Instant t) {
        Chain chain = new Chain();
        chain.setApplication(job.getApplication());
        chain.setName("chaine-alheure-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        ChainStep etape = new ChainStep();
        etape.setChain(chain);
        etape.setJob(job);
        etape.setName("etape-" + SEQ.incrementAndGet());
        etape = etapes.save(etape);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2034, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.PENDING);
        p.setScheduledAt(t);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(etape);
        r.setJob(job);
        r.setStatus(RunStatus.WAITING);
        r.setAttempt(0);
        return runs.save(r);
    }

    private Run runAval(Run amont, Job job) {
        ChainStep suite = new ChainStep();
        suite.setChain(amont.getProduction().getChain());
        suite.setJob(job);
        suite.setName("suite-" + SEQ.incrementAndGet());
        suite = etapes.save(suite);
        ChainDependency d = new ChainDependency();
        d.setStep(suite);
        d.setDependsOnStep(amont.getChainStep());
        dependances.save(d);
        Run r = new Run();
        r.setProduction(amont.getProduction());
        r.setChainStep(suite);
        r.setJob(job);
        r.setStatus(RunStatus.WAITING);
        r.setAttempt(0);
        return runs.save(r);
    }

    private Variable variable(VariableScope portee, Long id, String nom, String valeur, boolean secret) {
        Variable v = new Variable();
        v.setScope(portee);
        v.setScopeId(id);
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secret);
        return variables.saveAndFlush(v);
    }

    private List<Run> chargerAvecGraphe(List<Run> sources) {
        List<Long> productionsIds = sources.stream().map(r -> r.getProduction().getId()).toList();
        return new ArrayList<>(runs.chargerDesProductions(productionsIds));
    }

    private RunStatus statut(Run run) {
        return runs.statutDe(run.getId());
    }

    private double compteur(String resultat) {
        var c = metriques.find("scheduler_agent_lancer_prepares_total").tag("resultat", resultat).counter();
        return c == null ? 0 : c.count();
    }

    private List<MessageAgent> lancersEnAttente(Decl a, FauxAgent fa) throws Exception {
        String marqueur = "marqueur-" + SEQ.incrementAndGet();
        assertThat(registre.envoyer(a.id(), new MessageAgent.Acquitte(marqueur))).isTrue();
        while (!fa.attendre(MessageAgent.Acquitte.class, DELAI).lancementId().equals(marqueur)) {
            // marqueur plus ancien : on continue
        }
        return fa.recus().stream().filter(m -> m instanceof MessageAgent.Lancer).toList();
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
