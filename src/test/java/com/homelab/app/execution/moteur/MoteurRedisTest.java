package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Moteur Redis sans Spring : magasin en mémoire, configuration factice, exécuteurs de test. */
class MoteurRedisTest {

    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(1_000_000_200_000L);

    static class Horloge extends Clock {
        volatile Instant maintenant = T;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return maintenant; }
    }

    /** Configuration factice : prérequis par étape, priorité et ressources par job. */
    static class Source implements SourceConfiguration {
        final Map<Long, List<Prerequis>> prerequis = new HashMap<>();
        final Map<Long, Integer> priorites = new HashMap<>();
        final Set<Long> ressources = new HashSet<>();

        @Override public List<Prerequis> prerequis(long chaineId, int version, long etapeId) {
            return prerequis.getOrDefault(etapeId, List.of());
        }
        @Override public int priorite(long jobId) { return priorites.getOrDefault(jobId, 0); }
        @Override public boolean aDesRessources(long jobId) { return ressources.contains(jobId); }
        final Map<Long, Fin> fins = new HashMap<>();
        final Map<Long, String> payloads = new HashMap<>();
        final Map<Long, String> messages = new HashMap<>();
        @Override public Fin fin(long jobId) { return fins.getOrDefault(jobId, new Fin(0, 60, true)); }
        @Override public String payload(long jobId) { return payloads.get(jobId); }
        @Override public String messageErreur(EtatProduction p, EtatRun r) {
            String m = messages.get(r.jobId());
            if (m == null) {
                throw new IllegalArgumentException("payload illisible");
            }
            return m;
        }
        @Override public Contexte contexte(long chaineId) { return new Contexte("ENV", "chaine"); }
        @Override public Run construireRun(EtatProduction p, EtatRun r) {
            Run run = new Run();
            run.setId(r.id());
            return run;
        }
    }

    /** Exécuteur de test : enregistre les lancements ; places limitées si demandé. */
    static class Executeur implements RunExecutor {
        final JobType type;
        final List<Long> lances = Collections.synchronizedList(new ArrayList<>());
        volatile int places = Integer.MAX_VALUE;

        Executeur(JobType type) { this.type = type; }

        @Override public JobType type() { return type; }
        @Override public void dispatch(Run run) {
            lances.add(run.getId());
            if (places != Integer.MAX_VALUE) {
                places--;
            }
        }
        @Override public int placesLibres() { return places; }
    }

    Horloge horloge;
    ClockService clock;
    MagasinMemoire magasin;
    Source source;
    SchedulerProperties props;
    MetriquesSla sla;
    SchedulerMetrics metrics;

    @BeforeEach
    void init() {
        horloge = new Horloge();
        props = new SchedulerProperties();
        clock = new ClockService(horloge, props);
        magasin = new MagasinMemoire();
        source = new Source();
        sla = mock(MetriquesSla.class);
        metrics = new SchedulerMetrics(new SimpleMeterRegistry());
    }

    private MoteurRedis moteur(String instance, Executeur... executeurs) {
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn(instance);
        GardeRedis garde = new GardeRedis(magasin, lease, clock, new SimpleMeterRegistry(), source, metrics);
        return new MoteurRedis(magasin, source, List.of(executeurs), garde, sla, metrics, props, clock, instance);
    }

    /** Run WAITING (job et étape propres) ; la priorité du job est enregistrée dans la configuration. */
    private EtatRun run(long production, JobType type, int priorite) {
        long id = IDS.incrementAndGet();
        source.priorites.put(id, priorite);
        return new EtatRun(id, production, id, id, type, RunStatus.WAITING, 0, null, null, null, null, null, false, null);
    }

    private long production(Instant prevueLe, List<EtatRun> runs) {
        long p = IDS.incrementAndGet();
        List<EtatRun> liste = new ArrayList<>();
        for (EtatRun r : runs) {
            liste.add(new EtatRun(r.id(), p, r.etapeId(), r.jobId(), r.type(), r.statut(), 0, null, null, null, null, null,
                    r.sauteParOperateur(), null));
        }
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, prevueLe),
                liste);
        return p;
    }

    private EtatRun lu(long production, long run) {
        return magasin.run(production, run).orElseThrow();
    }

    @Test
    void runSansPrerequisPretALaCreation() {
        EtatRun a = run(0, JobType.SHELL, 0);
        EtatRun b = run(0, JobType.SHELL, 0);
        EtatRun d = run(0, JobType.SHELL, 0);
        EtatRun c = run(0, JobType.SHELL, 0);
        source.prerequis.put(b.etapeId(), List.of(new SourceConfiguration.Prerequis(a.etapeId(), DependencyCondition.ON_SUCCESS)));
        source.prerequis.put(c.etapeId(), List.of(new SourceConfiguration.Prerequis(d.etapeId(), DependencyCondition.ON_SUCCESS)));
        EtatRun dSaute = new EtatRun(d.id(), 0, d.etapeId(), d.jobId(), JobType.SHELL, RunStatus.SKIPPED, 0, null, T, null,
                null, null, true, "sauté");
        long p = production(null, List.of(a, b, dSaute, c));

        assertThat(moteur("pod-a", new Executeur(JobType.SHELL)).evaluer()).isEqualTo(2);

        assertThat(lu(p, a.id()).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(lu(p, b.id()).statut()).isEqualTo(RunStatus.WAITING); // son prérequis n'est pas terminé
        assertThat(lu(p, c.id()).statut()).isEqualTo(RunStatus.PENDING); // un saut opérateur compte comme DONE_OK
        assertThat(magasin.enFile(JobType.SHELL)).containsExactlyInAnyOrder(a.id(), c.id());
    }

    @Test
    void prioriteHauteSortEnPremier() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun zero = run(0, JobType.SHELL, 0);
        EtatRun dix = run(0, JobType.SHELL, 10);
        EtatRun moinsCinq = run(0, JobType.SHELL, -5);
        production(null, List.of(zero, dix, moinsCinq));
        moteur("pod-a", exec).cycle();
        assertThat(exec.lances).containsExactly(dix.id(), zero.id(), moinsCinq.id());
    }

    @Test
    void jamaisPlusQueLesPlaces() {
        Executeur exec = new Executeur(JobType.SHELL);
        exec.places = 3;
        List<EtatRun> runs = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            runs.add(run(0, JobType.SHELL, 0));
        }
        long p = production(null, runs);
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.cycle();
        moteur.cycle();
        assertThat(exec.lances).hasSize(3);
        assertThat(magasin.enFile(JobType.SHELL)).hasSize(7);
        assertThat(magasin.runs(p).stream().filter(r -> r.statut() == RunStatus.RUNNING)).hasSize(3);
        assertThat(magasin.runs(p).stream().filter(r -> r.statut() == RunStatus.PENDING)).hasSize(7);
    }

    @Test
    void limiteK8sGlobaleRespectee() {
        props.getK8s().setMaxConcurrent(2);
        Executeur exec = new Executeur(JobType.K8S_JOB);
        List<EtatRun> runs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            runs.add(run(0, JobType.K8S_JOB, 0));
        }
        production(null, runs);
        MoteurRedis moteur = moteur("pod-a", exec);
        for (int i = 0; i < 5; i++) {
            moteur.cycle();
        }
        assertThat(exec.lances).hasSize(2);
        assertThat(magasin.k8sEnCours()).isEqualTo(2);
        assertThat(magasin.enFile(JobType.K8S_JOB)).hasSize(3);
    }

    @Test
    void sansAcquittementWaitRienNEstLance() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        long p = production(null, List.of(r));
        MoteurRedis moteur = moteur("pod-a", exec);
        magasin.simulerNonAcquittement(true);
        moteur.cycle();
        assertThat(exec.lances).isEmpty();
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(lu(p, r.id()).tentative()).isZero();
        assertThat(magasin.enFile(JobType.SHELL)).containsExactly(r.id());

        magasin.simulerNonAcquittement(false);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(r.id());
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void deuxInstancesNePrennentJamaisLeMemeRun() throws Exception {
        List<EtatRun> runs = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            runs.add(run(0, JobType.SHELL, 0));
        }
        production(null, runs);
        Executeur ea = new Executeur(JobType.SHELL);
        Executeur eb = new Executeur(JobType.SHELL);
        props.getMoteur().setPriseLot(7);
        MoteurRedis a = moteur("pod-a", ea);
        MoteurRedis b = moteur("pod-b", eb);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch depart = new CountDownLatch(1);
            List<Future<?>> fs = new ArrayList<>();
            for (MoteurRedis m : List.of(a, b)) {
                fs.add(pool.submit(() -> {
                    depart.await();
                    for (int i = 0; i < 40; i++) {
                        m.cycle();
                    }
                    return null;
                }));
            }
            depart.countDown();
            for (Future<?> f : fs) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        List<Long> tous = new ArrayList<>(ea.lances);
        tous.addAll(eb.lances);
        assertThat(tous).hasSize(100).doesNotHaveDuplicates();
    }

    @Test
    void productionAnticipeeNeDemarrePasAvantPrevueLe() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        production(T.plusSeconds(60), List.of(r));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.cycle();
        assertThat(exec.lances).isEmpty();
        horloge.maintenant = T.plusSeconds(60);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(r.id());
    }

    @Test
    void runAvecRessourcesNEstPasPris() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        source.ressources.add(r.jobId());
        long p = production(null, List.of(r));
        moteur("pod-a", exec).cycle();
        assertThat(exec.lances).isEmpty();
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(lu(p, r.id()).motif()).isEqualTo("ressources : lot 8");
        assertThat(magasin.enFile(JobType.SHELL)).isEmpty();
    }

    @Test
    void runAgentNEstPasPris() {
        Executeur exec = new Executeur(JobType.AGENT);
        EtatRun r = run(0, JobType.AGENT, 0);
        long p = production(null, List.of(r));
        moteur("pod-a", exec).cycle();
        assertThat(exec.lances).isEmpty();
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(lu(p, r.id()).motif()).isEqualTo("agent : lot 13");
        assertThat(magasin.enFile(JobType.AGENT)).isEmpty();
    }

    @Test
    void retardDeDemarrageEcritDansLeMagasinSeulement() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        production(null, List.of(r));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.evaluer(); // mise en file à T
        horloge.maintenant = T.plusMillis(250);
        moteur.cycle();
        verify(sla).enregistrerDemarrage(eq("ENV"), eq("chaine"), eq("SHELL"), any(), eq("tete"), eq(250L));
        assertThat(exec.lances).containsExactly(r.id());
    }
}
