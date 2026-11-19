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
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lecture groupée de l'état des Jobs K8s : une passe d'avancement lit tous les Jobs en cours d'un seul appel (par
 * label) au lieu d'un GET par run ; un Job absent de la lecture groupée est relu individuellement (l'autorité).
 */
@SpringBootTest
class K8sPollGroupeTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired RunRepository runRepository;
    @Autowired RunStateService runState;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired SchedulerProperties properties;
    @Autowired VariableService variableService;

    private class K8sFactice extends K8sJobExecutor {
        final List<List<String>> lectures = new ArrayList<>();
        final List<String> getsIndividuels = new ArrayList<>();
        /** Jobs « du cluster » : nom -> (réussis, échoués). */
        final Map<String, int[]> cluster = new java.util.HashMap<>();
        /** Noms que la lecture groupée ne renvoie pas (mais que le GET individuel connaît). */
        final java.util.Set<String> invisiblesEnGroupe = new java.util.HashSet<>();
        boolean groupeEnPanne;

        K8sFactice() {
            super(runState, properties, variableService, null);
        }

        private io.fabric8.kubernetes.api.model.batch.v1.Job job(String nom) {
            int[] e = cluster.get(nom);
            return new JobBuilder().withNewMetadata().withName(nom).endMetadata()
                    .withNewStatus().withSucceeded(e[0] > 0 ? e[0] : null).withFailed(e[1] > 0 ? e[1] : null).endStatus().build();
        }

        @Override
        protected List<io.fabric8.kubernetes.api.model.batch.v1.Job> listerJobs(List<String> runIds) {
            lectures.add(runIds);
            if (groupeEnPanne) {
                throw new RuntimeException("API injoignable");
            }
            return runIds.stream().map(id -> "sched-run-" + id)
                    .filter(n -> cluster.containsKey(n) && !invisiblesEnGroupe.contains(n)).map(this::job).toList();
        }

        @Override
        protected io.fabric8.kubernetes.api.model.batch.v1.Job lireJob(String jobName) {
            getsIndividuels.add(jobName);
            return cluster.containsKey(jobName) ? job(jobName) : null;
        }
    }

    @Test
    void unSeulAppelPourToutesLesExecutionsEnCours() {
        K8sFactice k8s = new K8sFactice();
        List<Run> runs = List.of(running(), running(), running());
        k8s.cluster.put("sched-run-" + runs.get(0).getId(), new int[]{1, 0});   // réussi
        k8s.cluster.put("sched-run-" + runs.get(1).getId(), new int[]{0, 1});   // échoué
        k8s.cluster.put("sched-run-" + runs.get(2).getId(), new int[]{0, 0});   // en cours

        k8s.preparerPoll(runs);
        List<Boolean> changes = runs.stream().map(k8s::poll).toList();
        k8s.terminerPoll();

        assertThat(k8s.lectures).as("une seule lecture groupée").hasSize(1);
        assertThat(k8s.lectures.get(0)).hasSize(3);
        assertThat(k8s.getsIndividuels).as("aucune lecture individuelle").isEmpty();
        assertThat(changes).containsExactly(true, true, false);
        assertThat(statut(runs.get(0))).isEqualTo(RunStatus.DONE_OK);
        assertThat(statut(runs.get(1))).isEqualTo(RunStatus.DONE_KO);
        assertThat(statut(runs.get(2))).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void unJobAbsentDeLaLectureGroupeeEstRelu() {
        K8sFactice k8s = new K8sFactice();
        Run run = running();
        String nom = "sched-run-" + run.getId();
        k8s.cluster.put(nom, new int[]{1, 0});
        k8s.invisiblesEnGroupe.add(nom);

        k8s.preparerPoll(List.of(run));
        assertThat(k8s.poll(run)).isTrue();
        k8s.terminerPoll();

        assertThat(k8s.getsIndividuels).containsExactly(nom);
        assertThat(statut(run)).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void lectureGroupeeEnPanneRetombeSurLesLecturesIndividuelles() {
        K8sFactice k8s = new K8sFactice();
        Run run = running();
        String nom = "sched-run-" + run.getId();
        k8s.cluster.put(nom, new int[]{1, 0});
        k8s.groupeEnPanne = true;

        k8s.preparerPoll(List.of(run));
        assertThat(k8s.poll(run)).isTrue();
        k8s.terminerPoll();

        assertThat(k8s.getsIndividuels).containsExactly(nom);
        assertThat(statut(run)).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void horsPasseLaLectureEstIndividuelle() {
        K8sFactice k8s = new K8sFactice();
        Run run = running();
        k8s.cluster.put("sched-run-" + run.getId(), new int[]{0, 0});

        assertThat(k8s.poll(run)).isFalse();

        assertThat(k8s.lectures).isEmpty();
        assertThat(k8s.getsIndividuels).hasSize(1);
    }

    @Test
    void lesRunsSansReferenceK8sNeDeclenchentAucuneLecture() {
        K8sFactice k8s = new K8sFactice();
        Run run = running();
        run.setOutputRef(null);

        k8s.preparerPoll(List.of(run));
        k8s.terminerPoll();

        assertThat(k8s.lectures).isEmpty();
    }

    private RunStatus statut(Run r) {
        return runRepository.findById(r.getId()).orElseThrow().getStatus();
    }

    /** Run RUNNING portant sa référence de Job (tel que le moteur le relit à chaque passe). */
    private Run running() {
        String code = "K8SGRP-" + SEQUENCE.incrementAndGet();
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
        job.setTaskPayload("{\"image\":\"busybox:1\"}");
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
        run.setStatus(RunStatus.RUNNING);
        run.setAttempt(1);
        run.setStartedAt(Instant.now());
        run = runRepository.save(run);
        run.setOutputRef("k8s-job:app0000/sched-run-" + run.getId());
        return runRepository.save(run);
    }
}
