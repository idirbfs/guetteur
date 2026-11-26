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
        final Map<Long, List<com.homelab.app.execution.BesoinRessource>> ressources = new HashMap<>();
        final Map<Long, Long> agents = new HashMap<>();

        @Override public Long agentDuJob(long jobId) { return agents.get(jobId); }
        @Override public List<Prerequis> prerequis(long chaineId, int version, long etapeId) {
            return prerequis.getOrDefault(etapeId, List.of());
        }
        @Override public int priorite(long jobId) { return priorites.getOrDefault(jobId, 0); }
        @Override public List<com.homelab.app.execution.BesoinRessource> ressources(long jobId) {
            return ressources.getOrDefault(jobId, List.of());
        }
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

    GardeRedis garde;

    private MoteurRedis moteur(String instance, Executeur... executeurs) {
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn(instance);
        garde = new GardeRedis(magasin, lease, clock, new SimpleMeterRegistry(), source, metrics);
        return new MoteurRedis(magasin, source, List.of(executeurs), sla, metrics, props, clock, instance);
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
    void laBoucleDePriseSupplementairePrendEtLanceSaufSubChainEtK8s() {
        Executeur shell = new Executeur(JobType.SHELL);
        Executeur k8s = new Executeur(JobType.K8S_JOB);
        EtatRun a = run(0, JobType.SHELL, 0);
        EtatRun b = run(0, JobType.SHELL, 0);
        EtatRun k = run(0, JobType.K8S_JOB, 0);
        production(null, List.of(a, b, k));
        MoteurRedis moteur = moteur("pod-a", shell);
        moteur.evaluer();
        moteur.cyclePriseSupplementaire();
        assertThat(shell.lances).containsExactlyInAnyOrder(a.id(), b.id());
        assertThat(k8s.lances).as("K8S_JOB reste à la boucle principale").isEmpty();
        assertThat(magasin.enFile(JobType.K8S_JOB)).containsExactly(k.id());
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
    void runAvecRessourceLibreEstPrisEtGardeSonJeton() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        source.ressources.put(r.jobId(), List.of(new com.homelab.app.execution.BesoinRessource(900_001L, "mutex", 1, 1, 3600)));
        production(null, List.of(r));
        moteur("pod-a", exec).cycle();
        assertThat(exec.lances).containsExactly(r.id());
        assertThat(magasin.ressourceUtilisee(900_001L)).isEqualTo(1);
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
    void moteurMetUnRunAgentDansLaFileDeSonAgent() {
        Executeur exec = new Executeur(JobType.AGENT);
        EtatRun r = run(0, JobType.AGENT, 0);
        source.agents.put(r.jobId(), 77L);
        long p = production(null, List.of(r));
        moteur("pod-a", exec).cycle();
        assertThat(exec.lances).isEmpty(); // jamais pris par le moteur : remis par RemiseDesRuns
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(magasin.pretsPourAgent(77L, 10)).containsExactly(new com.homelab.app.execution.RefRun(p, r.id()));
        assertThat(magasin.pretsPourAgent(78L, 10)).isEmpty();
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

    // ---- lot 5 : fins, propagation, portes, erreur d'application, clôture, retries ----

    private static final SourceConfiguration.Fin SANS_RETRY = new SourceConfiguration.Fin(0, 60, true);

    /** Run déjà terminé à la création (statut donné). */
    private EtatRun termine(long production, JobType type, RunStatus statut) {
        long id = IDS.incrementAndGet();
        return new EtatRun(id, production, id, id, type, statut, 1, T, T, null, null, null, false, null);
    }

    private void prerequis(EtatRun run, EtatRun prerequis, DependencyCondition condition) {
        source.prerequis.computeIfAbsent(run.etapeId(), k -> new ArrayList<>())
                .add(new SourceConfiguration.Prerequis(prerequis.etapeId(), condition));
    }

    private void finir(long production, EtatRun run, RunStatus statut) {
        magasin.transition(production, run.id(), RunStatus.WAITING, RunStatus.RUNNING, Map.of("tentative", "1", "instance", "pod-a"));
        assertThat(magasin.terminer(production, run.id(), 1, statut, statut == RunStatus.DONE_OK ? 0 : 1, null, T))
                .isEqualTo(com.homelab.app.execution.ResultatTransition.FAITE);
    }

    @Test
    void finDUnPrerequisReveilleLesSuccesseurs() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun a = run(0, JobType.SHELL, 0);
        EtatRun b = run(0, JobType.SHELL, 0);
        prerequis(b, a, DependencyCondition.ON_SUCCESS);
        long p = production(null, List.of(a, b));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(a.id());
        moteur.cycle(); // rien n'a changé : B attend toujours, la production n'est plus à évaluer
        assertThat(exec.lances).containsExactly(a.id());
        assertThat(magasin.aEvaluer(T, 100)).doesNotContain(p);

        assertThat(magasin.terminer(p, a.id(), 1, RunStatus.DONE_OK, 0, null, T)).isEqualTo(com.homelab.app.execution.ResultatTransition.FAITE);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(a.id(), b.id());
    }

    @Test
    void aucuneFamineAuDelaDe500Productions() {
        Executeur exec = new Executeur(JobType.SHELL);
        for (int i = 0; i < 550; i++) { // 550 productions qui attendent un run en cours
            EtatRun a = run(0, JobType.SHELL, 0);
            EtatRun b = run(0, JobType.SHELL, 0);
            prerequis(b, a, DependencyCondition.ON_SUCCESS);
            long p = production(null, List.of(a, b));
            magasin.transition(p, a.id(), RunStatus.WAITING, RunStatus.RUNNING, Map.of("tentative", "1", "instance", "pod-x"));
        }
        List<EtatRun> prets = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            EtatRun r = run(0, JobType.SHELL, 0);
            production(null, List.of(r));
            prets.add(r);
        }
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.evaluer();
        moteur.evaluer(); // 500 productions par évaluation : la seconde atteint les dernières
        assertThat(magasin.enFile(JobType.SHELL)).containsExactlyInAnyOrderElementsOf(prets.stream().map(EtatRun::id).toList());
        assertThat(magasin.aEvaluer(T, 10_000)).isEmpty(); // celles qui attendent ne restent pas inscrites
    }

    @Test
    void echecDUnPrerequisSkippeLAvalSiSucces() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun a = run(0, JobType.SHELL, 0);
        EtatRun b = run(0, JobType.SHELL, 0);
        EtatRun c = run(0, JobType.SHELL, 0);
        prerequis(b, a, DependencyCondition.ON_SUCCESS);
        prerequis(c, b, DependencyCondition.ON_SUCCESS); // le saut se propage dans la même évaluation
        long p = production(null, List.of(a, b, c));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.cycle();
        finir(p, a, RunStatus.DONE_KO);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(a.id());
        assertThat(lu(p, b.id()).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(lu(p, c.id()).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(lu(p, b.id()).fin()).isEqualTo(T);
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO); // l'échec de A propage
    }

    @Test
    void echecDeclencheLAvalSiEchecEtToujours() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun a = run(0, JobType.SHELL, 0);
        EtatRun enEchec = run(0, JobType.SHELL, 0);
        EtatRun toujours = run(0, JobType.SHELL, 0);
        EtatRun enSucces = run(0, JobType.SHELL, 0);
        prerequis(enEchec, a, DependencyCondition.ON_FAILURE);
        prerequis(toujours, a, DependencyCondition.ALWAYS);
        prerequis(enSucces, a, DependencyCondition.ON_SUCCESS);
        long p = production(null, List.of(a, enEchec, toujours, enSucces));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.cycle();
        finir(p, a, RunStatus.DONE_KO);
        moteur.cycle();
        assertThat(exec.lances).containsExactlyInAnyOrder(a.id(), enEchec.id(), toujours.id());
        assertThat(lu(p, enSucces.id()).statut()).isEqualTo(RunStatus.SKIPPED);
    }

    @Test
    void sautDOperateurCompteCommeSuccesPourLAval() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun a = run(0, JobType.SHELL, 0);
        EtatRun b = run(0, JobType.SHELL, 0);
        prerequis(b, a, DependencyCondition.ON_SUCCESS);
        EtatRun aSaute = new EtatRun(a.id(), 0, a.etapeId(), a.jobId(), JobType.SHELL, RunStatus.SKIPPED, 0, null, T, null,
                null, null, true, "sauté");
        production(null, List.of(aSaute, b));
        moteur("pod-a", exec).cycle();
        assertThat(exec.lances).containsExactly(b.id());
    }

    private EtatRun porte(String operateur, EtatRun... entrees) {
        EtatRun g = run(0, JobType.GATE, 0);
        source.payloads.put(g.jobId(), operateur == null ? "pas du json" : "{\"operateur\":\"" + operateur + "\"}");
        for (EtatRun e : entrees) {
            prerequis(g, e, DependencyCondition.ON_SUCCESS);
        }
        return g;
    }

    @Test
    void porteEtVraieDoneOkPuisLAvalPart() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun b = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun g = porte("ET", a, b);
        EtatRun apres = run(0, JobType.SHELL, 0);
        prerequis(apres, g, DependencyCondition.ON_SUCCESS);
        long p = production(null, List.of(a, b, g, apres));
        moteur("pod-a", exec).cycle();
        assertThat(lu(p, g.id()).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu(p, g.id()).details()).contains("ET").contains("vraie");
        assertThat(exec.lances).containsExactly(apres.id());
    }

    @Test
    void porteFausseEstSkippeeSansEchecDeProduction() {
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun b = termine(0, JobType.SHELL, RunStatus.SKIPPED);
        EtatRun g = porte("ET", a, b); // B n'est pas un saut d'opérateur : une entrée fausse
        long p = production(null, List.of(a, b, g));
        moteur("pod-a", new Executeur(JobType.SHELL)).cycle();
        assertThat(lu(p, g.id()).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void porteOuXorNonXand() {
        EtatRun ok = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun ko = termine(0, JobType.SHELL, RunStatus.DONE_KO);
        EtatRun ou = porte("OU", ok, ko);
        EtatRun xor = porte("XOR", ok, ko);
        EtatRun xand = porte("XAND", ok, ko);
        EtatRun non = porte("NON", ko);
        EtatRun nonVrai = porte("NON", ok);
        long p = production(null, List.of(ok, ko, ou, xor, xand, non, nonVrai));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(lu(p, ou.id()).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu(p, xor.id()).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu(p, xand.id()).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(lu(p, non.id()).statut()).isEqualTo(RunStatus.DONE_OK); // l'entrée est fausse : NON(faux) = vrai
        assertThat(lu(p, nonVrai.id()).statut()).isEqualTo(RunStatus.SKIPPED); // l'entrée est vraie : NON(vrai) = faux
    }

    @Test
    void porteInvalideDoneKo() {
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun b = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun illisible = porte(null, a);
        EtatRun nonDeuxEntrees = porte("NON", a, b);
        long p = production(null, List.of(a, b, illisible, nonDeuxEntrees));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(lu(p, illisible.id()).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu(p, nonDeuxEntrees.id()).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu(p, nonDeuxEntrees.id()).details()).contains("exactement un lien entrant");
    }

    @Test
    void erreurApplicationMarqueLaProductionPuisDoneOk() {
        EtatRun e = run(0, JobType.ERREUR_APPLICATION, 0);
        source.messages.put(e.jobId(), "boum chez ACME");
        long p = production(null, List.of(e));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(lu(p, e.id()).statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(lu(p, e.id()).details()).isEqualTo("Application mise en erreur : boum chez ACME");
        assertThat(magasin.enErreur(p)).isTrue();
        assertThat(magasin.messageErreur(p)).hasValue("boum chez ACME");
        // tous les runs sont OK mais la production est en erreur
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void erreurApplicationNonSatisfaiteSkippeeSansMarquer() {
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_KO);
        EtatRun e = run(0, JobType.ERREUR_APPLICATION, 0);
        source.messages.put(e.jobId(), "boum");
        prerequis(e, a, DependencyCondition.ON_SUCCESS);
        long p = production(null, List.of(a, e));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(lu(p, e.id()).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(magasin.enErreur(p)).isFalse();
    }

    @Test
    void erreurApplicationIllisibleDoneKo() {
        EtatRun e = run(0, JobType.ERREUR_APPLICATION, 0); // aucun message configuré : la source refuse
        long p = production(null, List.of(e));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(lu(p, e.id()).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(magasin.enErreur(p)).isFalse();
    }

    @Test
    void clotureDoneOkQuandTousLesRunsSontTermines() {
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun b = termine(0, JobType.SHELL, RunStatus.SKIPPED);
        long p = production(null, List.of(a, b));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(magasin.aArchiver()).contains(p);
        assertThat(magasin.nombreProductionsActives(p)).isZero();
    }

    @Test
    void clotureDoneKoSiUnRunPropageSonEchecOuEstAborted() {
        long ko = production(null, List.of(termine(0, JobType.SHELL, RunStatus.DONE_KO)));
        long aborted = production(null, List.of(termine(0, JobType.SHELL, RunStatus.ABORTED)));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(magasin.production(ko).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(magasin.production(aborted).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void clotureDoneOkSiLEchecNePropagePas() {
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_KO);
        source.fins.put(a.jobId(), new SourceConfiguration.Fin(0, 60, false));
        long p = production(null, List.of(a));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void aucuneClotureAvecUnRunActif() {
        EtatRun a = termine(0, JobType.SHELL, RunStatus.DONE_OK);
        EtatRun enCours = new EtatRun(IDS.incrementAndGet(), 0, 1, 1, JobType.SHELL, RunStatus.RUNNING, 1, T, null, "pod-x", null,
                null, false, null);
        long p = production(null, List.of(a, enCours));
        moteur("pod-a", new Executeur(JobType.SHELL)).evaluer();
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.PENDING);
        assertThat(magasin.nombreProductionsActives(p)).isPositive();
    }

    @Test
    void retryRelanceApresLEcheance() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        source.fins.put(r.jobId(), new SourceConfiguration.Fin(1, 30, true));
        long p = production(null, List.of(r));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(r.id());
        assertThat(garde.echouer(r.id(), 1, 1, "ko")).isTrue();
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.PENDING);
        horloge.maintenant = T.plusSeconds(29);
        moteur.cycle();
        assertThat(exec.lances).hasSize(1);
        horloge.maintenant = T.plusSeconds(30);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(r.id(), r.id());
        assertThat(lu(p, r.id()).tentative()).isEqualTo(2);
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.RUNNING);
        // dernier essai en échec : DONE_KO et production clôturée
        assertThat(garde.echouer(r.id(), 2, 1, "ko")).isTrue();
        moteur.cycle();
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_KO);
    }

    @Test
    void runPrisNonDemarreEstRepris() {
        Executeur exec = new Executeur(JobType.SHELL);
        EtatRun r = run(0, JobType.SHELL, 0);
        long p = production(null, List.of(r));
        MoteurRedis moteur = moteur("pod-a", exec);
        moteur.evaluer();
        assertThat(magasin.prendre(JobType.SHELL, 1, 1, 0, "pod-mort", T)).hasSize(1); // pris, jamais démarré
        moteur.cycle();
        assertThat(exec.lances).isEmpty();
        horloge.maintenant = T.plusSeconds(31); // prise-perimee-ms = 30 000
        moteur.cycle();
        assertThat(exec.lances).containsExactly(r.id());
        assertThat(lu(p, r.id()).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void demarrageParLotLanceToutOuRienDuTout() {
        Executeur exec = new Executeur(JobType.SHELL);
        List<EtatRun> runs = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            runs.add(run(0, JobType.SHELL, 0));
        }
        long p = production(null, runs);
        MoteurRedis moteur = moteur("pod-a", exec);
        magasin.simulerNonAcquittement(true);
        moteur.cycle();
        assertThat(exec.lances).isEmpty();
        assertThat(magasin.runs(p)).allSatisfy(r -> assertThat(r.statut()).isEqualTo(RunStatus.PENDING));
        magasin.simulerNonAcquittement(false);
        moteur.cycle();
        assertThat(exec.lances).hasSize(7).doesNotHaveDuplicates();
    }

    @Test
    void uneEvaluationEnEchecEstReinscriteAPlusTard() {
        EtatRun a = run(0, JobType.SHELL, 0);
        long p = production(null, List.of(a));
        Source casse = new Source() {
            @Override public List<Prerequis> prerequis(long chaineId, int version, long etapeId) {
                throw new IllegalStateException("postgres indisponible");
            }
        };
        MoteurRedis moteur = new MoteurRedis(magasin, casse, List.of(new Executeur(JobType.SHELL)), sla, metrics, props, clock, "pod-a");
        assertThat(moteur.evaluer()).isZero(); // ne lève pas
        assertThat(magasin.aEvaluer(T, 100)).doesNotContain(p);
        assertThat(magasin.aEvaluer(T.plusSeconds(5), 100)).contains(p); // reprise à plus tard, pas perdue
    }
}
