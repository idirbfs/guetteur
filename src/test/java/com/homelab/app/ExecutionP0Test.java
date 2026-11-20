package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EngineLeaseRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.LeasePerdu;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tickets P0 du moteur : places d'exécution (#92), garde de lancement et tentatives périmées (#93), fencing du lease (#91).
 * Deux threads d'exécution seulement, pour observer la limite.
 */
@SpringBootTest(properties = "scheduler.worker-threads=2")
class ExecutionP0Test {

    @Autowired RunScheduler runScheduler;
    @Autowired RunStateService runState;
    @Autowired LeaseService leaseService;
    @Autowired EngineLeaseRepository leaseRepository;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @AfterEach
    void rendreLeLease() {
        leaseService.finDuTick();
        // contexte partagé : un lease laissé à une « autre instance » bloquerait le moteur des tests suivants
        leaseRepository.deleteAll();
    }

    // ------------------------------------------------------------------ #92 places d'exécution

    @Test
    void unRunNePasseRunningQueSIlAUnThread() throws Exception {
        List<Run> runs = productionDe("P0-PLACES", 5, "sleep 1");
        runScheduler.advance(); // un seul cran : WAITING -> PENDING puis PENDING -> RUNNING dans la limite des places

        assertThat(compter(runs, RunStatus.RUNNING)).as("2 threads : au plus 2 runs RUNNING").isLessThanOrEqualTo(2);
        List<Run> enAttente = runs.stream().map(this::relire).filter(r -> r.getStatus() == RunStatus.PENDING).toList();
        assertThat(enAttente).as("les autres restent PENDING au lieu d'attendre RUNNING dans une file").isNotEmpty();
        assertThat(enAttente).allSatisfy(r -> assertThat(r.getMotifAttente()).contains("thread d'exécution SHELL"));

        int maxRunning = 0;
        long limite = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < limite && compter(runs, RunStatus.DONE_OK) < runs.size()) {
            runScheduler.advanceEnChaine();
            maxRunning = Math.max(maxRunning, compter(runs, RunStatus.RUNNING));
            Thread.sleep(100);
        }
        assertThat(compter(runs, RunStatus.DONE_OK)).as("tous finissent").isEqualTo(runs.size());
        assertThat(maxRunning).as("jamais plus de RUNNING que de threads").isLessThanOrEqualTo(2);
        assertThat(runs).allSatisfy(r -> assertThat(relire(r).getAttempt()).as("aucune tentative perdue").isEqualTo(1));
    }

    // ------------------------------------------------------------------ #93 garde de lancement, tentatives périmées

    @Test
    void unRunQuiNEstPlusRunningNEstPasLance() {
        Run run = productionDe("P0-GARDE", 1, "true").get(0);
        assertThat(runState.tentativeLancable(run.getId())).as("WAITING : rien à lancer").isNull();
        forcer(run, RunStatus.RUNNING, 1);
        assertThat(runState.tentativeLancable(run.getId())).isEqualTo(1);
        forcer(run, RunStatus.ABORTED, 1);
        assertThat(runState.tentativeLancable(run.getId())).as("arrêté pendant le lancement : rien à lancer").isNull();
    }

    @Test
    void leResultatDUneTentativePerimeeEstIgnore() {
        Run run = productionDe("P0-TENTATIVE", 1, "true").get(0);
        forcer(run, RunStatus.RUNNING, 2); // la tentative 1 a été déclarée perdue puis relancée : la 2 tourne

        runState.markTerminalTentative(run, 1, RunStatus.DONE_OK, 0, null, "fin tardive de la tentative 1");
        assertThat(relire(run).getStatus()).as("la tentative 1 ne conclut pas la 2").isEqualTo(RunStatus.RUNNING);

        runState.handleFailureTentative(run, 1, 1, "échec tardif de la tentative 1");
        assertThat(relire(run).getStatus()).isEqualTo(RunStatus.RUNNING);

        runState.markTerminalTentative(run, 2, RunStatus.DONE_OK, 0, null, "fin de la tentative 2");
        assertThat(relire(run).getStatus()).as("la tentative courante conclut").isEqualTo(RunStatus.DONE_OK);
    }

    // ------------------------------------------------------------------ #91 fencing

    @Test
    void unRenouvellementParLeMemePorteurNeChangePasLEpoch() {
        leaseRepository.deleteAll();
        assertThat(leaseService.acquireEngineTick(90_000)).isTrue();
        long epoch = epoch();
        assertThat(leaseService.acquireEngineTick(90_000)).isTrue();
        assertThat(epoch()).as("même porteur : jeton de fencing inchangé").isEqualTo(epoch);
    }

    @Test
    void uneEcritureDuMoteurEstRefuseeSiLeLeaseAEteRepris() {
        leaseRepository.deleteAll();
        assertThat(leaseService.acquireEngineTick(90_000)).isTrue();
        leaseService.debutDuTick();
        leaseService.verifierFencing(); // toujours porteur : rien

        // l'autre réplique prend le lease pendant le tick (porteur et epoch changent)
        var lease = leaseRepository.findByLeaseName(LeaseService.ENGINE_TICK).orElseThrow();
        lease.setHolder("autre-replique");
        lease.setEpoch(lease.getEpoch() + 1);
        leaseRepository.save(lease);

        assertThatThrownBy(leaseService::verifierFencing).isInstanceOf(LeasePerdu.class);
        assertThatThrownBy(() -> runState.casRunLot(List.of(), RunStatus.WAITING, RunStatus.PENDING))
                .as("écriture par lot du moteur refusée").isInstanceOf(LeasePerdu.class);
        assertThatThrownBy(() -> runScheduler.advance()).as("l'avancement s'arrête").isInstanceOf(LeasePerdu.class);

        leaseService.finDuTick();
        leaseService.verifierFencing(); // hors passage moteur : aucune vérification (API, tests)
    }

    // ------------------------------------------------------------------ outils

    private long epoch() {
        return leaseRepository.findByLeaseName(LeaseService.ENGINE_TICK).orElseThrow().getEpoch();
    }

    private Run relire(Run run) {
        return runRepository.findById(run.getId()).orElseThrow();
    }

    private int compter(List<Run> runs, RunStatus statut) {
        return (int) runs.stream().filter(r -> relire(r).getStatus() == statut).count();
    }

    private void forcer(Run run, RunStatus statut, int tentative) {
        Run r = relire(run);
        r.setStatus(statut);
        r.setAttempt(tentative);
        r.setStartedAt(Instant.now());
        runRepository.save(r);
        jdbc.update("update run set instance_id = ? where id = ?", leaseService.instanceId(), r.getId());
    }

    /** Production RUNNING d'une chaîne à {@code n} étapes indépendantes (runs WAITING) au job SHELL {@code script}. */
    private List<Run> productionDe(String code, int n, String script) {
        Environment env = new Environment();
        env.setCode(code);
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload(script);
        job = jobRepository.save(job);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(job);
            s.setName("E" + i);
            s = chainStepRepository.save(s);
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(job);
            r.setChainStep(s);
            r.setStatus(RunStatus.WAITING);
            r.setAttempt(0);
            runs.add(runRepository.save(r));
        }
        return runs;
    }
}
