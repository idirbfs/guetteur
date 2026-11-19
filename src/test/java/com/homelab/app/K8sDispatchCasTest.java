package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.K8sJobExecutor;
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
 * Le dispatch K8S_JOB ne doit écrire dans le run que par des UPDATE ciblés : l'entité lue AVANT le CAS
 * PENDING -> RUNNING est périmée (statut PENDING, tentative 0, pas de date de début), et un
 * {@code save} d'entité complète réécrirait ces valeurs — il ramènerait le run de RUNNING à PENDING,
 * ou écraserait une transition faite entre-temps (abort opérateur, autre instance).
 * Le cluster Kubernetes est remplacé par une sous-classe factice (pas de Mockito sous ce JDK).
 */
@SpringBootTest
class K8sDispatchCasTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired RunRepository runRepository;
    @Autowired RunStateService runState;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired SchedulerProperties properties;
    @Autowired VariableService variableService;

    /** Exécuteur K8S dont le « cluster » est factice : mémorise les créations et suppressions de Job. */
    private class K8sFactice extends K8sJobExecutor {
        final List<String> crees = new ArrayList<>();
        final List<String> supprimes = new ArrayList<>();
        /** Exécuté PENDANT la création du Job, donc après le CAS PENDING -> RUNNING. */
        Runnable pendantLaCreation = () -> { };
        RuntimeException echecDeCreation;

        K8sFactice() {
            super(runState, properties, variableService, null);
        }

        /** La création s'exécute dans le thread appelant : les assertions suivent immédiatement le dispatch. */
        @Override
        protected void executer(Runnable creation) {
            creation.run();
        }

        @Override
        protected void creerJob(io.fabric8.kubernetes.api.model.batch.v1.Job job) {
            crees.add(job.getMetadata().getName());
            pendantLaCreation.run();
            if (echecDeCreation != null) {
                throw echecDeCreation;
            }
        }

        @Override
        protected boolean supprimerJob(String jobName) {
            supprimes.add(jobName);
            return true;
        }
    }

    /** Exécuteur qui garde le pool réel de création : la création est bloquée jusqu'à ce que le test la libère. */
    private class K8sAsynchrone extends K8sJobExecutor {
        final java.util.concurrent.CountDownLatch debut = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch liberation = new java.util.concurrent.CountDownLatch(1);
        final List<String> noms = new java.util.concurrent.CopyOnWriteArrayList<>();
        volatile String threadDeCreation;

        K8sAsynchrone() {
            super(runState, properties, variableService, null);
        }

        @Override
        protected void creerJob(io.fabric8.kubernetes.api.model.batch.v1.Job job) {
            threadDeCreation = Thread.currentThread().getName();
            debut.countDown();
            try {
                liberation.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            noms.add(job.getMetadata().getName());
        }
    }

    @Test
    void leDispatchRendLaMainAvantLaCreationDuJob() throws Exception {
        K8sAsynchrone executeur = new K8sAsynchrone();
        Run lu = runPending();

        executeur.dispatch(lu);

        // le tick a la main alors que le Job n'est pas encore créé : le run est RUNNING, sans référence
        assertThat(executeur.debut.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        Run pendant = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(pendant.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(pendant.getOutputRef()).isNull();
        assertThat(executeur.threadDeCreation).as("création hors du thread appelant").startsWith("k8s-dispatch-");
        executeur.liberation.countDown();
        for (int i = 0; i < 100 && runRepository.findById(lu.getId()).orElseThrow().getOutputRef() == null; i++) {
            Thread.sleep(50);
        }
        assertThat(runRepository.findById(lu.getId()).orElseThrow().getOutputRef())
                .matches("k8s-job:app0000/sched-run-" + lu.getId() + "-[0-9a-f]{8}");
        executeur.arreter();
    }

    @Test
    void unRunRunningSansJobReferenceDepuisTropLongtempsEstDeclarePerdu() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();
        assertThat(runState.markRunning(lu)).isTrue(); // CAS du dispatch : tentative 1, début de tentative posé
        Run run = runRepository.findById(lu.getId()).orElseThrow();
        run.setStartedAt(Instant.now().minusSeconds(3600));

        assertThat(executeur.poll(run)).isTrue();

        Run apres = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apres.getDetails()).contains("Création du job k8s perdue");
    }

    @Test
    void unRunRunningSansJobReferenceRecemmentAttendLaCreation() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();
        assertThat(runState.markRunning(lu)).isTrue();
        Run run = runRepository.findById(lu.getId()).orElseThrow();
        run.setStartedAt(Instant.now().minusSeconds(5));

        assertThat(executeur.poll(run)).isFalse();

        assertThat(runRepository.findById(lu.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void chaqueLancementCreeUnJobDeNomDifferentEtLeFaitExpirer() {
        // une relance de production ou une nouvelle tentative réutilise le même run : un nom de Job fixe faisait adopter l'ancien
        // Job terminé (faux succès ou faux échec immédiat)
        List<io.fabric8.kubernetes.api.model.batch.v1.Job> jobs = new ArrayList<>();
        K8sJobExecutor executeur = new K8sFactice() {
            @Override
            protected void creerJob(io.fabric8.kubernetes.api.model.batch.v1.Job job) {
                jobs.add(job);
                super.creerJob(job);
            }
        };
        Run lu = runPending();

        executeur.dispatch(lu);
        runState.casRun(lu.getId(), RunStatus.RUNNING, RunStatus.PENDING); // relance : même run, de nouveau PENDING
        executeur.dispatch(runRepository.findById(lu.getId()).orElseThrow());

        assertThat(jobs).hasSize(2);
        assertThat(jobs.get(0).getMetadata().getName()).isNotEqualTo(jobs.get(1).getMetadata().getName());
        assertThat(jobs.get(0).getMetadata().getName()).startsWith("sched-run-" + lu.getId() + "-");
        assertThat(jobs.get(0).getMetadata().getLabels()).containsEntry("ordonnanceur/run-id", String.valueOf(lu.getId()));
        assertThat(jobs.get(0).getSpec().getTtlSecondsAfterFinished()).as("Job et pods supprimés par Kubernetes après 6 h").isEqualTo(21600);
    }

    @Test
    void leRunResteRunningApresLeDispatchAvecSaReference() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();

        executeur.dispatch(lu);

        Run apres = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(apres.getStatus()).as("le dispatch ne doit pas ramener le run à PENDING").isEqualTo(RunStatus.RUNNING);
        assertThat(apres.getAttempt()).as("la tentative posée par le CAS est conservée").isEqualTo(1);
        assertThat(apres.getStartedAt()).as("le début de tentative posé par le CAS est conservé").isNotNull();
        assertThat(executeur.crees).hasSize(1);
        assertThat(executeur.crees.get(0)).matches("sched-run-" + lu.getId() + "-[0-9a-f]{8}");
        assertThat(apres.getOutputRef()).isEqualTo("k8s-job:app0000/" + executeur.crees.get(0));
    }

    @Test
    void unRunAborteDurantLaCreationDuJobResteAborteEtLeJobOrphelinEstSupprime() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();
        // l'opérateur arrête le run alors que le Job est en cours de création (après le CAS du dispatch)
        executeur.pendantLaCreation = () ->
                assertThat(runState.casRun(lu.getId(), RunStatus.RUNNING, RunStatus.ABORTED)).isTrue();

        executeur.dispatch(lu);

        Run apres = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(apres.getStatus()).as("l'abort concurrent ne doit pas être écrasé").isEqualTo(RunStatus.ABORTED);
        assertThat(apres.getEndedAt()).isNotNull();
        assertThat(apres.getOutputRef()).as("aucune référence écrite sur un run qui n'est plus RUNNING").isNull();
        assertThat(executeur.supprimes).as("personne ne suivra ce Job : il est supprimé")
                .containsExactly(executeur.crees.get(0));
    }

    @Test
    void ladoptionDUnJobDejaPresentLaisseLeRunRunning() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();
        executeur.echecDeCreation = new RuntimeException("jobs.batch \"sched-run-" + lu.getId() + "\" already exists");

        executeur.dispatch(lu);

        Run apres = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(apres.getAttempt()).isEqualTo(1);
        assertThat(apres.getOutputRef()).isEqualTo("k8s-job:app0000/" + executeur.crees.get(0));
        assertThat(executeur.supprimes).as("le Job adopté appartient au run : jamais supprimé").isEmpty();
    }

    @Test
    void ladoptionNEcrasePasUnAbortConcurrent() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();
        executeur.echecDeCreation = new RuntimeException("jobs.batch \"sched-run-" + lu.getId() + "\" already exists");
        executeur.pendantLaCreation = () ->
                assertThat(runState.casRun(lu.getId(), RunStatus.RUNNING, RunStatus.ABORTED)).isTrue();

        executeur.dispatch(lu);

        Run apres = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.ABORTED);
        assertThat(apres.getOutputRef()).isNull();
        assertThat(executeur.supprimes).as("le Job adopté d'un run arrêté ne sera pas suivi : supprimé")
                .containsExactly(executeur.crees.get(0));
    }

    @Test
    void unEchecDeCreationDuJobClotLeRunEnKo() {
        K8sFactice executeur = new K8sFactice();
        Run lu = runPending();
        executeur.echecDeCreation = new RuntimeException("cluster injoignable");

        executeur.dispatch(lu);

        // retryCount 0 : l'échec de création clôt le run en DONE_KO (chemin sans save, témoin de non-régression)
        Run apres = runRepository.findById(lu.getId()).orElseThrow();
        assertThat(apres.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apres.getDetails()).contains("Création du job k8s impossible");
    }

    /** Run PENDING tel que le moteur le lit (entité détachée, statut PENDING, tentative 0). */
    private Run runPending() {
        String code = "K8SCAS-" + SEQUENCE.incrementAndGet();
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
        job.setType(JobType.K8S_JOB);
        job.setTaskPayload("{\"image\":\"busybox:1\",\"command\":[\"/bin/sh\",\"-c\"],\"args\":[\"echo ok\"]}");
        job.setRetryCount(0);
        job = jobRepository.save(job);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);

        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setStatus(RunStatus.PENDING);
        run.setAttempt(0);
        return runRepository.save(run);
    }
}
