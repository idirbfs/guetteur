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
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Entretien du moteur Redis (lot 6) : retries, orphelins, timeouts, remises échouées. Magasin mémoire, horloge fausse. */
class EntretienMoteurTest {

    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(1_000_000_300_000L);

    /** Exécuteur d'un type sondé par poll (K8S, SUB_CHAIN). */
    static class Sonde extends MoteurRedisTest.Executeur {
        Sonde(JobType t) { super(t); }
        @Override public boolean sondeParPoll() { return true; }
    }

    /** Exécuteur à remise externe (AGENT). */
    static class Externe extends MoteurRedisTest.Executeur {
        Externe(JobType t) { super(t); }
        @Override public boolean remiseExterne() { return true; }
    }

    MoteurRedisTest.Horloge horloge;
    ClockService clock;
    MagasinMemoire magasin;
    MoteurRedisTest.Source source;
    SchedulerProperties props;
    SchedulerMetrics metrics;
    MeterRegistry registry;

    @BeforeEach
    void init() {
        horloge = new MoteurRedisTest.Horloge();
        props = new SchedulerProperties();
        clock = new ClockService(horloge, props);
        magasin = new MagasinMemoire();
        source = new MoteurRedisTest.Source();
        registry = new SimpleMeterRegistry();
        metrics = new SchedulerMetrics(registry);
    }

    private GardeRedis garde(String instance, MoteurRedisTest.Source src) {
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn(instance);
        return new GardeRedis(magasin, lease, clock, registry, src, metrics);
    }

    private EntretienMoteur entretien(String instance, MoteurRedisTest.Source src, MoteurRedisTest.Executeur... executeurs) {
        return new EntretienMoteur(magasin, src, List.of(executeurs), garde(instance, src), clock, props, registry, instance);
    }

    private MoteurRedis moteur(String instance, EntretienMoteur entretien, MoteurRedisTest.Executeur... executeurs) {
        return new MoteurRedis(magasin, source, List.of(executeurs), mock(MetriquesSla.class), metrics, props, clock, instance,
                entretien);
    }

    /** Run RUNNING démarré par {@code instance} à l'instant courant. */
    private EtatRun demarre(String instance, JobType type) {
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

    private void avancer(long secondes) {
        horloge.maintenant = horloge.maintenant.plusSeconds(secondes);
    }

    @Test
    void retryRelanceAEcheance() {
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        EtatRun r = demarre("pod-a", JobType.SHELL);
        source.fins.put(r.jobId(), new SourceConfiguration.Fin(1, 30, true));
        assertThat(garde("pod-a", source).echouer(r.id(), r.tentative(), 1, "boum")).isTrue();
        MoteurRedis moteur = moteur("pod-a", entretien("pod-a", source, exec), exec);

        avancer(10);
        moteur.cycle();
        assertThat(exec.lances).isEmpty();
        assertThat(lu(r).statut()).isEqualTo(RunStatus.PENDING);

        avancer(21);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(r.id());
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void orphelinShellReconcilieApresMortDInstance() {
        EntretienMoteur a = entretien("pod-a", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        EntretienMoteur b = entretien("pod-b", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        a.assurerBattement();
        EtatRun r = demarre("pod-a", JobType.SHELL);
        avancer(props.getMoteur().getInstanceTtlS() + 1); // pod-a ne bat plus

        b.entretenir();
        EtatRun apres = lu(r);
        assertThat(apres.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apres.code()).isEqualTo(500);
        assertThat(apres.details()).contains("pod-a");

        b.balayerOrphelins(clock.now()); // seconde passe : rien de plus
        assertThat(lu(r)).isEqualTo(apres);
        assertThat(magasin.instancesAvecRunsEnCours()).doesNotContain("pod-a");
    }

    @Test
    void orphelinAvecRetryEstReplanifie() {
        EntretienMoteur b = entretien("pod-b", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        EtatRun r = demarre("pod-a", JobType.SHELL);
        source.fins.put(r.jobId(), new SourceConfiguration.Fin(2, 30, true));
        avancer(60);
        b.entretenir();
        assertThat(lu(r).statut()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void runDUneInstanceVivanteNEstPasReconcilie() {
        EntretienMoteur a = entretien("pod-a", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        EntretienMoteur b = entretien("pod-b", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        a.assurerBattement();
        EtatRun r = demarre("pod-a", JobType.SHELL);
        avancer(5);
        b.entretenir();
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void runAgentJamaisReconcilie() {
        MoteurRedisTest.Executeur agent = new Externe(JobType.AGENT);
        EntretienMoteur b = entretien("pod-b", source, agent);
        EtatRun r = demarre("pod-a", JobType.AGENT); // instance morte (jamais battu)
        b.suivre(List.of(r));
        assertThat(magasin.echeancesProgrammees()).isEmpty(); // pas même d'échéance
        avancer(3 * 3600);
        b.entretenir();
        b.entretenir();
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
        // un timeout inscrit à la main est lui aussi ignoré
        magasin.programmerEcheances(Map.of(Echeance.timeout(r.productionId(), r.id(), r.tentative()), clock.now()));
        b.traiterEcheances(clock.now());
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void runK8sEtSousChaineJamaisReconcilies() {
        EntretienMoteur b = entretien("pod-b", source, new Sonde(JobType.K8S_JOB), new Sonde(JobType.SUB_CHAIN));
        EtatRun k = demarre("pod-a", JobType.K8S_JOB);
        EtatRun s = demarre("pod-a", JobType.SUB_CHAIN);
        avancer(3 * 3600);
        b.entretenir();
        magasin.programmerEcheances(Map.of(
                Echeance.timeout(k.productionId(), k.id(), k.tentative()), clock.now(),
                Echeance.timeout(s.productionId(), s.id(), s.tentative()), clock.now()));
        b.traiterEcheances(clock.now());
        assertThat(lu(k).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu(s).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void runPrisNonLanceRevientDansSaFile() {
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        magasin.evaluee(p);
        magasin.preparer(p, r, 1, clock.now());
        assertThat(magasin.prendre(JobType.SHELL, 10, 10, 0, "pod-a", clock.now())).hasSize(1); // jamais démarré

        avancer(props.getMoteur().getPrisePerimeeMs() / 1000 + 1);
        moteur("pod-b", entretien("pod-b", source, exec), exec).cycle();
        assertThat(exec.lances).containsExactly(r);
    }

    /** Magasin dont le premier {@code demarrerLot} démarre les runs puis lève, comme une coupure après le CAS. */
    static class MagasinCoupe extends MagasinMemoire {
        final AtomicBoolean coupe = new AtomicBoolean(true);
        final AtomicInteger remisesEnEchec = new AtomicInteger();

        @Override public List<ResultatDemarrage> demarrerLot(List<Prise> prises, Instant maintenant) {
            List<ResultatDemarrage> res = super.demarrerLot(prises, maintenant);
            if (coupe.getAndSet(false)) {
                throw new IllegalStateException("coupure après le CAS");
            }
            return res;
        }

        @Override public boolean remettreEnFile(long production, long run, String instance, Instant maintenant) {
            if (remisesEnEchec.getAndDecrement() > 0) {
                throw new IllegalStateException("redis indisponible");
            }
            return super.remettreEnFile(production, run, instance, maintenant);
        }
    }

    @Test
    void runDemarreJamaisLanceEstRemisEnFile() {
        MagasinCoupe coupe = new MagasinCoupe();
        coupe.remisesEnEchec.set(1); // la première remise échoue aussi : retentée au cycle suivant
        magasin = coupe;
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        MoteurRedis moteur = moteur("pod-a", entretien("pod-a", source, exec), exec);

        moteur.cycle(); // évalue, prend, démarre : coupure, le run reste RUNNING sans exécution
        assertThat(exec.lances).isEmpty();
        assertThat(magasin.run(p, r).orElseThrow().statut()).isEqualTo(RunStatus.RUNNING);

        moteur.cycle(); // première remise : échec
        assertThat(exec.lances).isEmpty();
        moteur.cycle(); // remise réussie, repris et lancé
        assertThat(exec.lances).containsExactly(r);
        assertThat(magasin.run(p, r).orElseThrow().tentative()).isEqualTo(1);
    }

    @Test
    void timeoutEchoueLeRunPerdu() {
        props.setTimeoutDefautSecondes(60); // seuil = max(15 min, 1 + 5) = 15 min
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        EntretienMoteur a = entretien("pod-a", source, exec);
        a.assurerBattement();
        EtatRun r = demarre("pod-a", JobType.SHELL);
        a.suivre(List.of(r));
        assertThat(magasin.echeancesProgrammees()).containsExactly(Echeance.timeout(r.productionId(), r.id(), 1));

        avancer(14 * 60);
        a.entretenir();
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);

        avancer(2 * 60);
        a.entretenir(); // l'instance est vivante (elle bat), mais l'exécution a disparu
        EtatRun apres = lu(r);
        assertThat(apres.statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(apres.details()).contains("aucune fin après 15 min");
        assertThat(magasin.echeancesProgrammees()).isEmpty();
    }

    @Test
    void timeoutDUneTentativePerimeeIgnore() {
        EntretienMoteur a = entretien("pod-a", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        EtatRun r = demarre("pod-a", JobType.SHELL);
        magasin.programmerEcheances(Map.of(Echeance.timeout(r.productionId(), r.id(), r.tentative() + 7), clock.now()));
        a.traiterEcheances(clock.now());
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(magasin.echeancesProgrammees()).isEmpty(); // retirée, rien conclu
    }

    @Test
    void echeanceEnEchecEstReinscrite() {
        AtomicBoolean casse = new AtomicBoolean(true);
        MoteurRedisTest.Source fragile = new MoteurRedisTest.Source() {
            @Override public Fin fin(long jobId) {
                if (casse.get()) {
                    throw new IllegalStateException("postgres indisponible");
                }
                return super.fin(jobId);
            }
        };
        EntretienMoteur a = entretien("pod-a", fragile, new MoteurRedisTest.Executeur(JobType.SHELL));
        EtatRun r = demarre("pod-a", JobType.SHELL);
        String membre = Echeance.timeout(r.productionId(), r.id(), r.tentative());
        magasin.programmerEcheances(Map.of(membre, clock.now()));

        a.traiterEcheances(clock.now());
        assertThat(magasin.echeancesProgrammees()).containsExactly(membre); // réinscrite
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(magasin.retirerEcheancesDues(clock.now(), 10)).isEmpty(); // pas avant le délai

        casse.set(false);
        avancer(6);
        a.traiterEcheances(clock.now());
        assertThat(lu(r).statut()).isEqualTo(RunStatus.DONE_KO);
    }

    @Test
    void balayageSousVerrouUneSeuleReplique() {
        EntretienMoteur b = entretien("pod-b", source, new MoteurRedisTest.Executeur(JobType.SHELL));
        EtatRun r = demarre("pod-a", JobType.SHELL);
        assertThat(magasin.prendreVerrou(EntretienMoteur.VERROU_ORPHELINS, "pod-c", 30_000)).isTrue(); // une autre réplique balaie
        b.balayerOrphelins(clock.now());
        assertThat(lu(r).statut()).isEqualTo(RunStatus.RUNNING);

        magasin.rendreVerrou(EntretienMoteur.VERROU_ORPHELINS, "pod-c");
        b.balayerOrphelins(clock.now());
        assertThat(lu(r).statut()).isEqualTo(RunStatus.DONE_KO);
        assertThat(magasin.prendreVerrou(EntretienMoteur.VERROU_ORPHELINS, "pod-c", 30_000)).isTrue(); // rendu par b
    }

    @Test
    void lesRetriesNeSontPasAffames() {
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        EtatRun r = demarre("pod-a", JobType.SHELL);
        source.fins.put(r.jobId(), new SourceConfiguration.Fin(1, 0, true));
        assertThat(garde("pod-a", source).echouer(r.id(), r.tentative(), 1, "boum")).isTrue();
        Map<String, Instant> beaucoup = new java.util.HashMap<>();
        for (int i = 0; i < 600; i++) {
            beaucoup.put(Echeance.timeout(1, 100 + i, 1), T.minusSeconds(3600 + i)); // plus anciennes que le retry
        }
        magasin.programmerEcheances(beaucoup);

        avancer(1);
        moteur("pod-a", entretien("pod-a", source, exec), exec).cycle();
        assertThat(exec.lances).containsExactly(r.id());
    }
}
