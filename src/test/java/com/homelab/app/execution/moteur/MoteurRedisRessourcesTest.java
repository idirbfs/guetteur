package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Ressources MUTEX et QUOTA dans le moteur Redis (lot 8, #222) : magasin en mémoire, configuration factice. */
class MoteurRedisRessourcesTest {

    private static final Instant T = Instant.parse("2026-11-23T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(2_000_000_300_000L);

    MoteurRedisTest.Horloge horloge;
    MagasinMemoire magasin;
    MoteurRedisTest.Source source;
    MoteurRedisTest.Executeur exec;
    MoteurRedis moteur;
    SchedulerProperties props;
    ClockService clock;

    @BeforeEach
    void init() {
        horloge = new MoteurRedisTest.Horloge();
        props = new SchedulerProperties();
        clock = new ClockService(horloge, props);
        magasin = new MagasinMemoire();
        source = new MoteurRedisTest.Source();
        exec = new MoteurRedisTest.Executeur(JobType.SHELL);
    }

    private MoteurRedis moteur() {
        LeaseService lease = mock(LeaseService.class);
        when(lease.instanceId()).thenReturn("pod-a");
        moteur = new MoteurRedis(magasin, source, List.of(exec), mock(MetriquesSla.class),
                new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
        return moteur;
    }

    private static BesoinRessource besoin(long id, String nom, int quantite, int capacite) {
        return new BesoinRessource(id, nom, quantite, capacite, 3600);
    }

    private static long ressource() {
        return IDS.incrementAndGet();
    }

    /** Run WAITING dont le job consomme ces ressources, de priorité donnée. */
    private EtatRun run(int priorite, BesoinRessource... besoins) {
        long id = IDS.incrementAndGet();
        source.priorites.put(id, priorite);
        if (besoins.length > 0) {
            source.ressources.put(id, List.of(besoins));
        }
        return new EtatRun(id, 0, id, id, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null);
    }

    private long production(EtatRun... runs) {
        long p = IDS.incrementAndGet();
        List<EtatRun> liste = new ArrayList<>();
        for (EtatRun r : runs) {
            liste.add(new EtatRun(r.id(), p, r.etapeId(), r.jobId(), r.type(), r.statut(), 0, null, null, null, null, null, false, null));
        }
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null), liste);
        return p;
    }

    private EtatRun lu(long p, EtatRun r) {
        return magasin.run(p, r.id()).orElseThrow();
    }

    private void finir(long p, EtatRun r, RunStatus statut) {
        magasin.terminer(p, r.id(), null, statut, statut == RunStatus.DONE_OK ? 0 : 1, null, clock.now());
    }

    @Test
    void mutexUnSeulALaFoisPuisLeSuivant() {
        long m = ressource();
        EtatRun a = run(0, besoin(m, "mutex", 1, 1));
        EtatRun b = run(0, besoin(m, "mutex", 1, 1));
        long p = production(a, b);
        MoteurRedis moteur = moteur();

        moteur.cycle();
        assertThat(exec.lances).hasSize(1);
        EtatRun attend = exec.lances.contains(a.id()) ? b : a;
        assertThat(lu(p, attend).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(magasin.enFile(JobType.SHELL)).doesNotContain(attend.id());

        finir(p, exec.lances.contains(a.id()) ? a : b, RunStatus.DONE_OK);
        moteur.cycle();

        assertThat(exec.lances).containsExactlyInAnyOrder(a.id(), b.id());
        assertThat(magasin.ressourceUtilisee(m)).isEqualTo(1);
    }

    @Test
    void quotaAdmetNRunsEtLeSuivantAttend() {
        long q = ressource();
        List<EtatRun> runs = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            runs.add(run(0, besoin(q, "quota", 1, 2)));
        }
        long p = production(runs.toArray(EtatRun[]::new));

        moteur().cycle();

        assertThat(exec.lances).hasSize(2);
        assertThat(magasin.ressourceUtilisee(q)).isEqualTo(2);
        assertThat(runs.stream().filter(r -> lu(p, r).statut() == RunStatus.PENDING && !exec.lances.contains(r.id()))).hasSize(1);
    }

    @Test
    void toutOuRienLeMoteurNePrendRienSurLaRessourceLibre() {
        long a = ressource();
        long b = ressource();
        EtatRun detient = run(10, besoin(b, "b", 1, 1));
        EtatRun veut = run(0, besoin(a, "a", 1, 1), besoin(b, "b", 1, 1));
        production(detient);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        long p = production(veut);
        moteur.cycle();

        assertThat(exec.lances).containsExactly(detient.id());
        assertThat(magasin.ressourceUtilisee(a)).as("rien pris sur la ressource libre").isZero();
        assertThat(magasin.ressourceUtilisee(b)).isEqualTo(1);
        assertThat(lu(p, veut).statut()).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void motifDAttenteDecritLaRessource() {
        long m = ressource();
        EtatRun a = run(10, besoin(m, "mutex-base", 1, 1));
        production(a);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        EtatRun b = run(0, besoin(m, "mutex-base", 1, 1));
        long p = production(b);
        moteur.cycle();

        assertThat(lu(p, b).motif()).contains("mutex-base").contains("1/1");
        assertThat(magasin.enAttente(m, 10)).extracting(r -> r.runId()).containsExactly(b.id());
    }

    @Test
    void libereALaFinPeuImporteLeStatut() {
        long m = ressource();
        EtatRun a = run(10, besoin(m, "mutex", 1, 1));
        long p = production(a);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        EtatRun b = run(5, besoin(m, "mutex", 1, 1));
        EtatRun c = run(0, besoin(m, "mutex", 1, 1));
        long p2 = production(b, c);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(a.id());
        finir(p, a, RunStatus.DONE_OK);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(a.id(), b.id());
        finir(p2, b, RunStatus.DONE_KO);
        moteur.cycle();

        assertThat(exec.lances).containsExactly(a.id(), b.id(), c.id());
    }

    @Test
    void retryRelibereEtReserveDeNouveau() {
        long m = ressource();
        EtatRun a = run(0, besoin(m, "mutex", 1, 1));
        long p = production(a);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        assertThat(exec.lances).containsExactly(a.id());

        magasin.planifierRetry(p, a.id(), 1, 1, "KO", clock.now(), clock.now().plusSeconds(60));
        assertThat(magasin.ressourceUtilisee(m)).isZero();
        horloge.maintenant = T.plusSeconds(61);
        moteur.cycle();

        assertThat(exec.lances).containsExactly(a.id(), a.id());
        assertThat(magasin.ressourceUtilisee(m)).isEqualTo(1);
    }

    @Test
    void laPrioriteDepartageLesAttentes() {
        long m = ressource();
        EtatRun detient = run(100, besoin(m, "mutex", 1, 1));
        long p = production(detient);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        EtatRun bas = run(0, besoin(m, "mutex", 1, 1));
        EtatRun haut = run(10, besoin(m, "mutex", 1, 1));
        production(bas, haut);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(detient.id());

        finir(p, detient, RunStatus.DONE_OK);
        moteur.cycle();

        assertThat(exec.lances).containsExactly(detient.id(), haut.id());
    }

    @Test
    void aPrioriteEgaleLAnciennetePrime() {
        long m = ressource();
        EtatRun detient = run(100, besoin(m, "mutex", 1, 1));
        long p1 = production(detient);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        EtatRun ancien = run(0, besoin(m, "mutex", 1, 1));
        production(ancien);
        moteur.cycle();
        horloge.maintenant = T.plusSeconds(5);
        EtatRun recent = run(0, besoin(m, "mutex", 1, 1));
        production(recent);
        moteur.cycle();
        assertThat(exec.lances).containsExactly(detient.id());

        finir(p1, detient, RunStatus.DONE_OK);
        moteur.cycle();

        assertThat(exec.lances).containsExactly(detient.id(), ancien.id());
    }

    @Test
    void runArreteEntreLesDeuxScriptsRendLesJetons() {
        long m = ressource();
        long[] visee = new long[2];
        magasin = new MagasinMemoire() {
            @Override
            public boolean preparerReserve(long productionId, long runId, Long score, Instant maintenant) {
                // un opérateur arrête le run entre le script de réservation et le script de mise en file
                transition(productionId, runId, RunStatus.WAITING, RunStatus.SKIPPED, Map.of());
                visee[0] = runId;
                return super.preparerReserve(productionId, runId, score, maintenant);
            }
        };
        EtatRun a = run(0, besoin(m, "mutex", 1, 1));
        long p = production(a);

        moteur().cycle();

        assertThat(visee[0]).isEqualTo(a.id());
        assertThat(lu(p, a).statut()).isEqualTo(RunStatus.SKIPPED);
        assertThat(magasin.ressourceUtilisee(m)).as("jetons rendus").isZero();
        assertThat(exec.lances).isEmpty();
    }

    @Test
    void unRunEnCoursGardeSonJetonMemeApresLeTtl() {
        long m = ressource();
        EtatRun detient = run(10, besoin(m, "mutex", 1, 1));
        long p = production(detient);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        EtatRun attend = run(0, besoin(m, "mutex", 1, 1));
        production(attend);
        moteur.cycle();

        horloge.maintenant = T.plusSeconds(2 * 3600);
        moteur.cycle();
        moteur.cycle();

        assertThat(magasin.ressourceUtilisee(m)).isEqualTo(1);
        assertThat(exec.lances).containsExactly(detient.id());
        assertThat(lu(p, detient).statut()).isEqualTo(RunStatus.RUNNING);
    }

    @Test
    void uneReservationPerimeeSansPlaceRepartEnReservation() {
        long m = ressource();
        exec.places = 0; // jamais pris : la réservation vieillit en file
        EtatRun a = run(0, besoin(m, "mutex", 1, 1));
        long p = production(a);
        MoteurRedis moteur = moteur();
        moteur.cycle();
        assertThat(magasin.enFile(JobType.SHELL)).contains(a.id());

        horloge.maintenant = T.plusSeconds(3601);
        moteur.cycle();

        assertThat(lu(p, a).statut()).isEqualTo(RunStatus.PENDING);
        assertThat(magasin.ressourceUtilisee(m)).as("réservée de nouveau, une seule fois").isEqualTo(1);
        assertThat(magasin.enFile(JobType.SHELL)).containsOnlyOnce(a.id());
    }

    @Test
    void sansRessourceLeMoteurNeChangePas() {
        EtatRun a = run(0);
        production(a);
        moteur().cycle();
        assertThat(exec.lances).containsExactly(a.id());
    }
}
