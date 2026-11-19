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
import com.homelab.app.scheduler.AlertService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Avancement « en chaîne » : un prérequis terminé débloque ses dépendants, et un run prêt est lancé, dans le même
 * tick, au lieu d'un cran par tick. Les exécuteurs sont factices (une exécution qui se termine aussitôt).
 */
@SpringBootTest
class MoteurReactifTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunStateService runState;
    @Autowired ClockService clock;
    @Autowired SchedulerProperties properties;
    @Autowired SchedulerMetrics metrics;
    @Autowired AlertService alerts;
    @Autowired com.homelab.app.scheduler.Engine engine;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;

    /** Exécuteur SHELL factice : lancé, le run se termine tout de suite en succès ; mémorise l'ordre des lancements. */
    private class Instantane implements RunExecutor {
        final List<Long> lances = new ArrayList<>();

        @Override
        public JobType type() {
            return JobType.SHELL;
        }

        @Override
        public void dispatch(Run run) {
            lances.add(run.getId());
            assertThat(runState.casRun(run.getId(), RunStatus.PENDING, RunStatus.RUNNING)).isTrue();
            assertThat(runState.casRun(run.getId(), RunStatus.RUNNING, RunStatus.DONE_OK)).isTrue();
        }
    }

    /** Exécuteur K8S factice : le run reste RUNNING (un Job qui tourne) jusqu'à ce que le test le termine. */
    private class JobsQuiTournent implements RunExecutor {
        final List<Long> lances = new ArrayList<>();

        @Override
        public JobType type() {
            return JobType.K8S_JOB;
        }

        @Override
        public void dispatch(Run run) {
            lances.add(run.getId());
            assertThat(runState.casRun(run.getId(), RunStatus.PENDING, RunStatus.RUNNING)).isTrue();
        }
    }

    /** Exécuteur SHELL factice démarré par lot (comme le vrai) : le CAS PENDING -> RUNNING est fait par le moteur. */
    private class ParLot implements RunExecutor {
        final List<Long> lances = new ArrayList<>();

        @Override
        public JobType type() {
            return JobType.SHELL;
        }

        @Override
        public boolean demarrageParLot() {
            return true;
        }

        @Override
        public void dispatch(Run run) {
            lances.add(run.getId());
            assertThat(runState.casRun(run.getId(), RunStatus.RUNNING, RunStatus.DONE_OK)).isTrue();
        }
    }

    private RunScheduler moteur(RunExecutor... executeurs) {
        return new RunScheduler(productionRepository, runRepository, dependencyRepository, List.of(executeurs),
                metrics, alerts, runState, clock, properties);
    }

    @Test
    void uneChaineDeQuatreEtapesSeTermineEnUnSeulAvancement() {
        Instantane executeur = new Instantane();
        Production prod = chaine(4, false);

        int passes = moteur(executeur).advanceEnChaine();

        assertThat(statuts(prod)).containsOnly(RunStatus.DONE_OK);
        assertThat(siennes(executeur, prod)).as("chaque étape est lancée une fois").hasSize(4);
        assertThat(passes).as("4 niveaux x (déblocage + lancement) puis une passe sans changement").isGreaterThan(1);
        assertThat(productionRepository.findById(prod.getId()).orElseThrow().getStatus()).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void unSeulCranParAppelAvecAdvance() {
        Instantane executeur = new Instantane();
        Production prod = chaine(4, false);

        moteur(executeur).advance();

        // un cran : seule la tête de chaîne est prête (WAITING -> PENDING), rien n'est lancé
        assertThat(statuts(prod).stream().filter(s -> s == RunStatus.DONE_OK)).isEmpty();
        assertThat(siennes(executeur, prod)).isEmpty();
    }

    @Test
    void uneTeteDemarreeParLotEstLanceeDesLaPremierePasse() {
        ParLot executeur = new ParLot();
        Production prod = chaine(3, false);
        List<Long> ids = runRepository.findByProductionId(prod.getId()).stream().map(Run::getId).toList();

        moteur(executeur).advance();

        // WAITING -> PENDING -> RUNNING dans la même passe : la tête n'attend plus la passe suivante
        assertThat(executeur.lances.stream().filter(ids::contains)).as("seule la tête est lancée").hasSize(1);
        assertThat(statuts(prod).stream().filter(s -> s == RunStatus.DONE_OK)).hasSize(1);
        moteur(executeur).advanceEnChaine();
        assertThat(statuts(prod)).containsOnly(RunStatus.DONE_OK);
    }

    @Test
    void lOrdreDesIdentifiantsNeRetardePasLesDependants() {
        Instantane executeur = new Instantane();
        // les runs des dernières étapes sont créés AVANT ceux de leurs prérequis : un seul passage ne les débloquerait pas
        Production prod = chaine(5, true);

        moteur(executeur).advanceEnChaine();

        assertThat(statuts(prod)).containsOnly(RunStatus.DONE_OK);
    }

    @Test
    void unEchecSePropageJusquAuBoutDansLeMemeAvancement() {
        Instantane executeur = new Instantane();
        Production prod = chaine(4, true);
        // la première étape échoue d'avance
        Run premier = runRepository.findByProductionId(prod.getId()).stream()
                .filter(r -> "E0".equals(r.getChainStep().getName())).findFirst().orElseThrow();
        runState.casRun(premier.getId(), RunStatus.WAITING, RunStatus.PENDING);
        runState.casRun(premier.getId(), RunStatus.PENDING, RunStatus.RUNNING);
        runState.casRun(premier.getId(), RunStatus.RUNNING, RunStatus.DONE_KO);

        moteur(executeur).advanceEnChaine();

        assertThat(runRepository.findByProductionId(prod.getId()).stream()
                .filter(r -> !"E0".equals(r.getChainStep().getName())).map(Run::getStatus))
                .containsOnly(RunStatus.SKIPPED);
        assertThat(siennes(executeur, prod)).isEmpty();
    }

    @Test
    void laBorneDePassesLimiteLeTravailDUnTick() {
        Instantane executeur = new Instantane();
        Production prod = chaine(6, false);
        int avant = properties.getMaxPassesPerTick();
        try {
            properties.setMaxPassesPerTick(2);
            int passes = moteur(executeur).advanceEnChaine();
            assertThat(passes).isEqualTo(2);
            assertThat(statuts(prod)).as("tout n'est pas terminé : le tick suivant continue").contains(RunStatus.WAITING);
        } finally {
            properties.setMaxPassesPerTick(avant);
        }
        moteur(executeur).advanceEnChaine();
        assertThat(statuts(prod)).containsOnly(RunStatus.DONE_OK);
    }

    @Test
    void leTickRapideFaitAvancerUneProductionActiveSansRecalculerLesDeclencheurs() {
        Production prod = chaine(3, false);

        assertThat(engine.tickRapide()).as("une production active : avancement effectué").isTrue();

        // l'exécution SHELL réelle (« true ») est asynchrone : au moins la tête de chaîne a quitté WAITING
        assertThat(statuts(prod)).anyMatch(s -> s != RunStatus.WAITING);
        // rien ne doit rester actif pour les autres tests : la production est terminée par un exécuteur factice
        moteur(new Instantane()).advanceEnChaine();
        moteur(new Instantane()).advanceEnChaine();
    }

    /** Lancements de l'exécuteur factice qui concernent cette production (la base de test est partagée). */
    private List<Long> siennes(Instantane executeur, Production prod) {
        List<Long> ids = runRepository.findByProductionId(prod.getId()).stream().map(Run::getId).toList();
        return executeur.lances.stream().filter(ids::contains).toList();
    }

    @Test
    void laLimiteDeRunsK8sSimultanesRetientLesAutresEnPending() {
        JobsQuiTournent executeur = new JobsQuiTournent();
        Production prod = independantes(8, JobType.K8S_JOB);
        int avant = properties.getK8s().getMaxConcurrent();
        long dejaEnCours = runRepository.compter(RunStatus.RUNNING, JobType.K8S_JOB);
        try {
            properties.getK8s().setMaxConcurrent((int) dejaEnCours + 3);
            RunScheduler moteur = moteur(executeur);

            moteur.advanceEnChaine();
            List<Run> siens = runRepository.findByProductionId(prod.getId());
            assertThat(siens.stream().filter(r -> r.getStatus() == RunStatus.RUNNING)).as("3 places").hasSize(3);
            assertThat(siens.stream().filter(r -> r.getStatus() == RunStatus.PENDING)).as("les autres attendent").hasSize(5);

            // un Job se termine : une place se libère, un seul run de plus est lancé
            Run fini = siens.stream().filter(r -> r.getStatus() == RunStatus.RUNNING).findFirst().orElseThrow();
            assertThat(runState.casRun(fini.getId(), RunStatus.RUNNING, RunStatus.DONE_OK)).isTrue();
            moteur.advanceEnChaine();
            siens = runRepository.findByProductionId(prod.getId());
            assertThat(siens.stream().filter(r -> r.getStatus() == RunStatus.RUNNING)).hasSize(3);
            assertThat(siens.stream().filter(r -> r.getStatus() == RunStatus.PENDING)).hasSize(4);

            // sans place libre, rien de plus n'est lancé
            int lancesAvant = executeur.lances.size();
            moteur.advanceEnChaine();
            assertThat(executeur.lances).hasSize(lancesAvant);
        } finally {
            properties.getK8s().setMaxConcurrent(avant);
            // rien ne doit rester actif pour les autres tests
            runRepository.findByProductionId(prod.getId()).forEach(r -> {
                runState.casRun(r.getId(), RunStatus.RUNNING, RunStatus.DONE_OK);
                runState.casRun(r.getId(), RunStatus.PENDING, RunStatus.ABORTED);
                runState.casRun(r.getId(), RunStatus.WAITING, RunStatus.ABORTED);
            });
        }
    }

    @Test
    void laLimiteNeConcernePasLesAutresTypes() {
        Instantane executeur = new Instantane();
        Production prod = independantes(6, JobType.SHELL);
        int avant = properties.getK8s().getMaxConcurrent();
        try {
            properties.getK8s().setMaxConcurrent(0);
            moteur(executeur).advanceEnChaine();
            assertThat(statuts(prod)).containsOnly(RunStatus.DONE_OK);
        } finally {
            properties.getK8s().setMaxConcurrent(avant);
        }
    }

    /** n étapes sans dépendance du type donné, runs PENDING. */
    private Production independantes(int n, JobType type) {
        String code = "LIMITE-" + SEQUENCE.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(type);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        for (int i = 0; i < n; i++) {
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(job);
            s.setName("S" + i);
            s = chainStepRepository.save(s);
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(job);
            r.setChainStep(s);
            r.setStatus(RunStatus.PENDING);
            r.setAttempt(0);
            runRepository.save(r);
        }
        return prod;
    }

    @Test
    void unRunDejaPrisParUnAutreFilNeFaitPasTournerLesPassesJusquALaBorne() {
        // Cas de la relance d'une production depuis une requête HTTP : l'avancement tourne dans le rappel « après commit » et
        // partage le contexte de persistance de l'appelant, qui garde des runs dans un état périmé (PENDING alors que la base dit
        // RUNNING). Le lancement échoue alors (CAS perdu) : cela ne doit pas compter comme un changement, sinon la boucle va
        // jusqu'à la borne de passes en relançant 16 fois le même run.
        JobsQuiTournent executeur = new JobsQuiTournent();
        Production prod = independantes(16, JobType.K8S_JOB);
        int avantPlaces = properties.getK8s().getMaxConcurrent();
        properties.getK8s().setMaxConcurrent(1000);
        try {
            int[] passes = new int[1];
            new org.springframework.transaction.support.TransactionTemplate(txManager).executeWithoutResult(st -> {
                runRepository.findByProductionId(prod.getId()).forEach(r -> { }); // charge les runs (PENDING) dans le contexte de l'appelant
                // un autre fil les prend en base, hors de ce contexte
                runRepository.findByProductionId(prod.getId());
                new org.springframework.transaction.support.TransactionTemplate(txManager,
                        new org.springframework.transaction.support.DefaultTransactionDefinition(
                                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW))
                        .executeWithoutResult(autre -> runRepository.findByProductionId(prod.getId()).stream().skip(1)
                                .forEach(r -> runRepository.cas(r.getId(), RunStatus.PENDING, RunStatus.RUNNING, Instant.now(), null)));
                passes[0] = moteur(executeur).advanceEnChaine();
            });
            assertThat(passes[0]).as("converge au lieu d'aller à la borne de 50 passes").isLessThanOrEqualTo(3);
            // le premier run (resté PENDING en base) est lancé une fois ; les 15 pris par l'autre fil ne sont jamais relancés
            assertThat(executeur.lances.stream().filter(id -> runRepository.findByProductionId(prod.getId()).stream().anyMatch(r -> r.getId().equals(id))))
                    .as("un seul lancement").hasSize(1);
        } finally {
            properties.getK8s().setMaxConcurrent(avantPlaces);
            runRepository.findByProductionId(prod.getId()).forEach(r -> runState.casRun(r.getId(), RunStatus.RUNNING, RunStatus.DONE_OK));
        }
    }

    private List<RunStatus> statuts(Production prod) {
        return runRepository.findByProductionId(prod.getId()).stream().map(Run::getStatus).toList();
    }

    /**
     * Chaîne linéaire E0 -> E1 -> ... ; tous les runs WAITING. {@code inverse} : les runs sont créés dans l'ordre inverse
     * (les identifiants des dépendants sont plus petits que ceux de leurs prérequis).
     */
    private Production chaine(int n, boolean inverse) {
        String code = "REACTIF-" + SEQUENCE.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);

        List<ChainStep> etapes = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(job);
            s.setName("E" + i);
            etapes.add(chainStepRepository.save(s));
            if (i > 0) {
                ChainDependency d = new ChainDependency();
                d.setStep(etapes.get(i));
                d.setDependsOnStep(etapes.get(i - 1));
                d.setCondition(DependencyCondition.ON_SUCCESS);
                dependencyRepository.save(d);
            }
        }
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        for (int k = 0; k < n; k++) {
            int i = inverse ? n - 1 - k : k;
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(job);
            r.setChainStep(etapes.get(i));
            r.setStatus(RunStatus.WAITING);
            r.setAttempt(0);
            runRepository.save(r);
        }
        return prod;
    }
}
