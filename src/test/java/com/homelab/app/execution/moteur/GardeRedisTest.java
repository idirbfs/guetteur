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

    /** Run PENDING pris par {@code instance}, production mémorisée dans la garde. */
    private long[] runPris(String instance) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, 1, 1, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        Instant t = Instant.parse("2026-11-23T10:00:00Z");
        magasin.preparer(p, r, 1, t);
        Prise prise = magasin.prendre(JobType.SHELL, 100, 100, 0, instance).stream()
                .filter(x -> x.runId() == r).findFirst().orElseThrow();
        assertThat(magasin.demarrer(p, r, prise.jeton(), t).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        garde.memoriser(r, p);
        return new long[]{p, r};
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
        Run run = new Run();
        run.setId(x[1]);
        assertThat(runState.remettreEnAttenteSansLancement(x[1])).isTrue();
        assertThat(magasin.run(x[0], x[1]).orElseThrow().statut()).isEqualTo(RunStatus.PENDING);
        assertThat(magasin.enFile(JobType.SHELL)).contains(x[1]);
    }

    @Test
    void finNonTraiteeNEcritRienEnBase() {
        long[] x = runPris(lease.instanceId());
        Run run = new Run();
        run.setId(x[1]);
        long avant = runs.count();
        double compteur = fins();
        runState.markTerminal(run, RunStatus.DONE_OK, 0, null, "ok");
        runState.handleFailure(run, 1, "ko");
        runState.markTerminalTentative(run, 1, RunStatus.DONE_OK, 0, null, "ok");
        runState.handleFailureTentative(run, 1, 1, "ko");
        assertThat(runState.terminerLot(List.of(new RunStateService.FinDeRun(run, 0, null, "ok")))).isEmpty();
        assertThat(runs.count()).isEqualTo(avant);
        assertThat(fins()).isEqualTo(compteur + 5);
        assertThat(magasin.run(x[0], x[1]).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING); // lot 5 : inchangé
    }

    private double fins() {
        var c = registry.find("scheduler_moteur_fins_non_traitees_total").counter();
        return c == null ? 0 : c.count();
    }
}
