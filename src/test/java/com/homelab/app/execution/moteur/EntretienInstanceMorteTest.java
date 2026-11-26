package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Echeance;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Filet 2 : reprise des runs RUNNING d'une instance morte absents de l'index par instance. */
class EntretienInstanceMorteTest {

    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(1_000_000_500_000L);

    MoteurRedisTest.Horloge horloge;
    ClockService clock;
    MagasinMemoire magasin;
    MoteurRedisTest.Source source;
    SchedulerProperties props;
    MeterRegistry registry;
    EntretienMoteur entretien;

    @BeforeEach
    void init() {
        horloge = new MoteurRedisTest.Horloge();
        props = new SchedulerProperties();
        clock = new ClockService(horloge, props);
        magasin = new MagasinMemoire();
        source = new MoteurRedisTest.Source();
        registry = new SimpleMeterRegistry();
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-b");
        GardeRedis garde = new GardeRedis(magasin, lease, clock, registry, source, new SchedulerMetrics(registry));
        entretien = new EntretienMoteur(magasin, source, List.of(
                new MoteurRedisTest.Executeur(JobType.SHELL),
                new EntretienMoteurTest.Sonde(JobType.HTTP),
                new EntretienMoteurTest.Sonde(JobType.K8S_JOB),
                new EntretienMoteurTest.Sonde(JobType.SUB_CHAIN),
                new EntretienMoteurTest.Externe(JobType.AGENT)), garde, clock, props, registry, "pod-b");
    }

    /** Run RUNNING d'une instance (l'index du magasin mémoire est calculé : il ne peut pas être « perdu », la passe ne le lit de toute façon pas). */
    private EtatRun perdu(String instance, JobType type) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, type, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        magasin.evaluee(p);
        magasin.preparer(p, r, 1, clock.now());
        Prise prise = magasin.prendre(type, 100, 100, 0, instance, clock.now()).stream()
                .filter(x -> x.runId() == r).findFirst().orElseThrow();
        assertThat(magasin.demarrer(p, r, prise.jeton(), clock.now()).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
        return magasin.run(p, r).orElseThrow();
    }

    private EtatRun lu(EtatRun r) {
        return magasin.run(r.productionId(), r.id()).orElseThrow();
    }

    /** Arme le minuteur puis lance un parcours complet après l'échéance. */
    private Instant parcourir() {
        entretien.reevaluerActives(0, T);
        Instant apres = T.plusSeconds(props.getMoteur().getReevaluationSecuriteS() + 1L);
        entretien.reevaluerActives(0, apres);
        return apres;
    }

    private double mortes() {
        return registry.counter("scheduler_moteur_orphelins_total", "motif", "instance_morte").count();
    }

    @Test
    void runExecuteDansLaJvmMorteEstEchoue() {
        EtatRun r = perdu("pod-a", JobType.SHELL);
        parcourir();
        EtatRun apres = lu(r);
        assertThat(apres.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apres.details()).contains("pod-a");
        assertThat(mortes()).isEqualTo(1);
    }

    @Test
    void runSondeDeLInstanceMorteEstEchoueImmediatementSansEcheance() {
        EtatRun r = perdu("pod-a", JobType.HTTP);
        Instant apres = parcourir();
        EtatRun fin = lu(r);
        assertThat(fin.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fin.details()).contains("l'instance pod-a s'est arrêtée");
        assertThat(magasin.retirerEcheancesDues(apres.plusSeconds(100_000), 100)).isEmpty();
        assertThat(mortes()).isEqualTo(1);
    }

    @Test
    void leRetryDuJobEstAppliqueAuRunSondeDeLInstanceMorte() {
        EtatRun r = perdu("pod-a", JobType.HTTP);
        source.fins.put(r.jobId(), new SourceConfiguration.Fin(1, 30, true));
        parcourir();
        assertThat(lu(r).statut()).isNotEqualTo(RunStatus.DONE_KO).isNotEqualTo(RunStatus.RUNNING);
        assertThat(mortes()).isEqualTo(1);
    }

    @Test
    void runDUneInstanceVivanteResteIntact() {
        magasin.battreInstance("pod-a", props.getMoteur().getInstanceTtlS(), T.plusSeconds(1000));
        EtatRun r = perdu("pod-a", JobType.SHELL);
        EtatRun s = perdu("pod-a", JobType.HTTP);
        Instant apres = T.plusSeconds(props.getMoteur().getReevaluationSecuriteS() + 1L);
        magasin.battreInstance("pod-a", props.getMoteur().getInstanceTtlS(), apres);
        entretien.reevaluerActives(0, T);
        entretien.reevaluerActives(0, apres);
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu(s).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(magasin.retirerEcheancesDues(apres.plusSeconds(100_000), 100)).isEmpty();
        assertThat(mortes()).isZero();
    }

    @Test
    void runDeLInstanceCouranteResteIntact() {
        EtatRun r = perdu("pod-b", JobType.SHELL);
        EtatRun s = perdu("pod-b", JobType.HTTP);
        Instant apres = parcourir();
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu(s).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(magasin.retirerEcheancesDues(apres.plusSeconds(100_000), 100)).isEmpty();
        assertThat(mortes()).isZero();
    }

    @Test
    void agentK8sEtSousChaineSontIntacts() {
        List<EtatRun> runs = List.of(perdu("pod-a", JobType.AGENT), perdu("pod-a", JobType.K8S_JOB),
                perdu("pod-a", JobType.SUB_CHAIN));
        Instant apres = parcourir();
        runs.forEach(r -> assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING));
        assertThat(magasin.retirerEcheancesDues(apres.plusSeconds(100_000), 100)).isEmpty();
        assertThat(mortes()).isZero();
    }
}
