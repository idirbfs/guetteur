package com.homelab.app.execution.moteur;

import com.homelab.app.domain.*;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** Garde de lancement et fins en mode redis (magasin en mémoire) : rien n'est écrit dans postgres. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class GardeRedisTest {

    private static final AtomicLong IDS = new AtomicLong(1_000_000_100_000L);

    @Autowired GardeRedis garde;
    @Autowired MagasinExecutions magasin;
    @Autowired RunStateService runState;
    @Autowired RunRepository runs;
    @Autowired com.homelab.app.scheduler.LeaseService lease;
    @Autowired MeterRegistry registry;

    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");

    /** Run RUNNING (démarré par {@code instance}) d'un job de ce type ; la production est retirée de aEvaluer. */
    private long[] runPris(String instance, JobType type, long jobId) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, 1, jobId, type, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        magasin.preparer(p, r, 1, T);
        Prise prise = magasin.prendre(type, 100, 100, 0, instance).stream()
                .filter(x -> x.runId() == r).findFirst().orElseThrow();
        assertThat(magasin.demarrer(p, r, prise.jeton(), T).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        magasin.evaluee(p);
        return new long[]{p, r};
    }

    private long[] runPris(String instance) {
        return runPris(instance, JobType.SHELL, 1);
    }

    @Test
    void tentativeLancableSeulementSiRunningACetteInstance() {
        long[] mien = runPris(lease.instanceId());
        long[] autre = runPris("autre-instance");
        assertThat(garde.tentativeLancable(mien[1])).isEqualTo(1);
        assertThat(runState.tentativeLancable(mien[1])).isEqualTo(1); // aiguillé par RunStateService
        assertThat(garde.tentativeLancable(autre[1])).isNull();
        magasin.transition(mien[0], mien[1], RunStatus.RUNNING, RunStatus.ABORTED, java.util.Map.of());
        assertThat(garde.tentativeLancable(mien[1])).isNull();
    }

    @Test
    void runInconnuNEstPasLancable() {
        assertThat(garde.tentativeLancable(42L)).isNull();
        assertThat(garde.tentativeLancable(null)).isNull();
        assertThat(runState.tentativeLancable(43L)).isNull();
    }

    @Test
    void remiseSansLancementRemetLeRunEnFile() {
        long[] x = runPris(lease.instanceId());
        assertThat(runState.remettreEnAttenteSansLancement(x[1])).isTrue();
        assertThat(magasin.run(x[0], x[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        assertThat(magasin.enFile(JobType.SHELL)).contains(x[1]);
    }

    @Autowired com.homelab.app.repository.JobRepository jobs;
    @Autowired com.homelab.app.repository.EnvironmentRepository environments;
    @Autowired com.homelab.app.repository.ChainRepository chaines;
    private Long chaineId;

    private long chaine() {
        if (chaineId == null) {
            Environment env = new Environment();
            env.setCode("GARDE-" + IDS.incrementAndGet());
            env = environments.save(env);
            Chain c = new Chain();
            c.setEnvironment(env);
            c.setName("chaine-garde");
            chaineId = chaines.save(c).getId();
        }
        return chaineId;
    }

    /** Job réel (retries, propagation) : la configuration de fin est lue dans postgres. */
    private long job(int retries, int delai) {
        Job j = new Job();
        j.setChainId(chaine());
        j.setName("garde-" + IDS.incrementAndGet());
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j.setRetryCount(retries);
        j.setRetryDelaySeconds(delai);
        return jobs.save(j).getId();
    }

    private static Run run(long id) {
        Run run = new Run();
        run.setId(id);
        return run;
    }

    @Test
    void succesConclutLeRunSansEcrireEnBase() {
        long[] x = runPris(lease.instanceId());
        long avant = runs.count();
        runState.markTerminal(run(x[1]), RunStatus.DONE_OK, 0, null, "ok");
        EtatRun r = magasin.run(x[0], x[1]).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.code()).isZero();
        assertThat(r.details()).isEqualTo("ok");
        assertThat(runs.count()).isEqualTo(avant);
        assertThat(magasin.aEvaluer(T, 1000)).contains(x[0]); // la production sera réévaluée
        assertThat(magasin.productionDuRun(x[1])).isEmpty();
    }

    @Test
    void detailsTropLongsSontBornes() {
        long[] x = runPris(lease.instanceId());
        runState.markTerminal(run(x[1]), RunStatus.DONE_OK, 0, null, "y".repeat(2000));
        assertThat(magasin.run(x[0], x[1]).orElseThrow().details()).hasSize(EtatRun.DETAILS_MAX);
    }

    @Test
    void echecSansRetryEstDoneKo() {
        long[] x = runPris(lease.instanceId(), JobType.SHELL, job(0, 60));
        runState.handleFailure(run(x[1]), 3, "ko");
        EtatRun r = magasin.run(x[0], x[1]).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.code()).isEqualTo(3);
    }

    @Test
    void echecAvecRetryPlanifieUnNouvelEssaiJusquAuDernier() {
        long jobId = job(2, 5); // 3 tentatives au plus
        long[] x = runPris(lease.instanceId(), JobType.SHELL, jobId);
        for (int tentative = 1; tentative <= 2; tentative++) {
            runState.handleFailureTentative(run(x[1]), tentative, 1, "échec " + tentative);
            EtatRun r = magasin.run(x[0], x[1]).orElseThrow();
            assertThat(r.statut()).isEqualTo(RunStatus.PENDING);
            assertThat(r.tentative()).isEqualTo(tentative);
            assertThat(magasin.enFile(JobType.SHELL)).doesNotContain(x[1]);
            assertThat(magasin.relancerRetries(java.time.Instant.now(), 1000)).isZero(); // 5 s de délai (horloge réelle)
            assertThat(magasin.relancerRetries(java.time.Instant.now().plusSeconds(60), 1000)).isEqualTo(1);
            Prise p = magasin.prendre(JobType.SHELL, 100, 100, 0, lease.instanceId()).stream()
                    .filter(y -> y.runId() == x[1]).findFirst().orElseThrow();
            assertThat(magasin.demarrer(p.productionId(), p.runId(), p.jeton(), T).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        }
        runState.handleFailureTentative(run(x[1]), 3, 9, "dernier échec");
        EtatRun r = magasin.run(x[0], x[1]).orElseThrow();
        assertThat(r.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.tentative()).isEqualTo(3);
        assertThat(r.code()).isEqualTo(9);
    }

    @Test
    void finDUneTentativePerimeeIgnoree() {
        long[] x = runPris(lease.instanceId(), JobType.SHELL, job(2, 5));
        runState.markTerminalTentative(run(x[1]), 5, RunStatus.DONE_OK, 0, null, "ok");
        runState.handleFailureTentative(run(x[1]), 5, 1, "ko");
        assertThat(magasin.run(x[0], x[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(magasin.aEvaluer(T, 1000)).doesNotContain(x[0]);
    }

    @Test
    void finDUnRunAbortedEstIgnoree() {
        long[] x = runPris(lease.instanceId());
        magasin.transition(x[0], x[1], RunStatus.RUNNING, RunStatus.ABORTED, java.util.Map.of());
        runState.markTerminal(run(x[1]), RunStatus.DONE_OK, 0, null, "ok");
        assertThat(magasin.run(x[0], x[1]).orElseThrow().statut()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void lotConclutLesRunsRunningSeulement() {
        long[] a = runPris(lease.instanceId());
        long[] b = runPris(lease.instanceId());
        long[] c = runPris(lease.instanceId());
        magasin.transition(c[0], c[1], RunStatus.RUNNING, RunStatus.ABORTED, java.util.Map.of());
        var conclus = runState.terminerLot(List.of(
                new RunStateService.FinDeRun(run(a[1]), 0, null, "a", 1),
                new RunStateService.FinDeRun(run(b[1]), 0, null, "b"),
                new RunStateService.FinDeRun(run(c[1]), 0, null, "c", 1)));
        assertThat(conclus).containsExactlyInAnyOrder(a[1], b[1]);
        assertThat(magasin.run(a[0], a[1]).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.run(b[0], b[1]).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.run(c[0], c[1]).orElseThrow().statut()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void runInconnuCompteLaFinNonTraitee() {
        double avant = fins();
        runState.markTerminal(run(424242L), RunStatus.DONE_OK, 0, null, "ok");
        runState.handleFailure(run(424243L), 1, "ko");
        assertThat(fins()).isEqualTo(avant + 2);
    }

    @Test
    void referencerSiRunning() {
        long[] x = runPris(lease.instanceId(), JobType.K8S_JOB, 1);
        assertThat(runState.referencerSiRunning(x[1], "k8s-job:ns/job-1")).isTrue();
        runState.markTerminal(run(x[1]), RunStatus.DONE_OK, 0, null, "ok");
        assertThat(runState.referencerSiRunning(x[1], "k8s-job:ns/job-1")).isFalse();
        assertThat(runState.referencerSiRunning(99L, "x")).isFalse();
    }

    @Test
    void k8sRendLaPlaceALaFin() {
        long[] x = runPris(lease.instanceId(), JobType.K8S_JOB, 1);
        int avant = magasin.k8sEnCours();
        assertThat(avant).isPositive();
        runState.markTerminal(run(x[1]), RunStatus.DONE_KO, 1, null, "ko");
        assertThat(magasin.k8sEnCours()).isEqualTo(avant - 1);
    }

    private double fins() {
        var c = registry.find("scheduler_moteur_fins_non_traitees_total").counter();
        return c == null ? 0 : c.count();
    }
}
