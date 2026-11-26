package com.homelab.app.execution.moteur;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Le moteur alimente l'observateur de la contre-pression (#259) avec le retard de chaque run démarré, hors K8S_JOB. */
class ObservationRetardMoteurTest {

    private static final Instant T = Instant.parse("2026-11-26T10:00:00Z");
    private static final AtomicLong IDS = new AtomicLong(1_000_000_800_000L);

    private final MoteurRedisTest.Horloge horloge = new MoteurRedisTest.Horloge();
    private final SchedulerProperties props = new SchedulerProperties();
    private final ClockService clock = new ClockService(horloge, props);
    private final MagasinMemoire magasin = new MagasinMemoire();
    private final MoteurRedisTest.Source source = new MoteurRedisTest.Source();

    private long production(JobType type) {
        long p = IDS.incrementAndGet();
        long r = IDS.incrementAndGet();
        magasin.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 26), 0, ProductionStatus.PENDING, 1, null),
                List.of(new EtatRun(r, p, r, r, type, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        return p;
    }

    @Test
    void retardDesRunsDemarresHorsK8s() {
        MoteurRedis moteur = new MoteurRedis(magasin, source,
                List.of(new MoteurRedisTest.Executeur(JobType.SHELL), new MoteurRedisTest.Executeur(JobType.K8S_JOB)),
                mock(MetriquesSla.class), new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
        ObservateurRetardDemarrage observateur = new ObservateurRetardDemarrage();
        moteur.setObservateurRetard(observateur);
        long fenetre = props.getMoteur().getContrePression().getFenetreMs();

        horloge.maintenant = T;
        production(JobType.K8S_JOB);
        moteur.evaluer(); // K8S_JOB en file à T
        horloge.maintenant = T.plusSeconds(4);
        production(JobType.SHELL);
        moteur.evaluer(); // SHELL en file à T + 4 s
        horloge.maintenant = T.plusSeconds(5);
        moteur.cycle(); // les deux démarrent : SHELL avec 1 s de retard, K8S_JOB avec 5 s (non compté)

        assertThat(observateur.retardMoyen(T.plusSeconds(5), fenetre)).isEqualTo(1000);
    }

    @Test
    void sansObservateurLeMoteurFonctionneCommeAvant() {
        MoteurRedisTest.Executeur exec = new MoteurRedisTest.Executeur(JobType.SHELL);
        MoteurRedis moteur = new MoteurRedis(magasin, source, List.of(exec), mock(MetriquesSla.class),
                new SchedulerMetrics(new SimpleMeterRegistry()), props, clock, "pod-a");
        horloge.maintenant = T;
        production(JobType.SHELL);
        moteur.cycle();
        assertThat(exec.lances).hasSize(1);
    }
}
