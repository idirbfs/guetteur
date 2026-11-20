package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Création et démarrage parallèles sur un vrai PostgreSQL : une production par chaîne et par occurrence, jamais de doublon,
 * tous les runs démarrés, et le nombre de transactions validées (commits) par créneau avec et sans regroupement en lots.
 */
// les 60 runs d'un créneau partent ensemble : un thread SHELL par run (sinon, à 8 threads, 52 restent PENDING faute de place)
@org.springframework.test.context.TestPropertySource(properties = "scheduler.worker-threads=64")
class OrdonnancementParalleleTest extends AbstractPostgresTest {

    private static final AtomicInteger N = new AtomicInteger();
    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
    private static final int CHAINES = 60;

    @Autowired TriggerScheduler triggerScheduler;
    @Autowired RunScheduler runScheduler;
    @Autowired SchedulerProperties properties;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired JdbcTemplate jdbc;

    private List<Chain> preparer(Instant dernierTir, String payload) {
        Environment app = new Environment();
        app.setCode("PAR-" + N.incrementAndGet());
        app = environmentRepository.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + app.getCode());
        job.setType(JobType.SHELL);
        job.setTaskPayload(payload);
        job = jobRepository.save(job);
        List<Chain> chaines = new ArrayList<>();
        for (int i = 0; i < CHAINES; i++) {
            Chain c = new Chain();
            c.setEnvironment(app);
            c.setName("c" + i + "-" + N.incrementAndGet());
            c = chainRepository.save(c);
            ChainStep s = new ChainStep();
            s.setChain(c);
            s.setJob(job);
            s.setName("etape");
            stepRepository.save(s);
            JobTrigger t = new JobTrigger();
            t.setTargetType(TargetType.CHAIN);
            t.setTargetId(c.getId());
            t.setScheduleType(ScheduleType.CYCLIC);
            t.setCycleSeconds(60);
            t.setCatchUpPolicy(CatchUpPolicy.NONE);
            t.setEnabled(true);
            t.setLastFiredAt(dernierTir);
            triggerRepository.save(t);
            chaines.add(c);
        }
        return chaines;
    }

    /**
     * Transactions d'écriture validées jusqu'ici : seules celles-ci consomment un identifiant de transaction (et un fsync au
     * commit) ; les lectures n'en prennent pas. Chaque appel en consomme un lui-même (compensé par les différences de deux
     * appels, qui comptent donc une unité de trop, retranchée au calcul).
     */
    private long commits() {
        return jdbc.queryForObject("select txid_current()", Long.class);
    }

    private void desactiver(List<Chain> chaines) {
        for (Chain c : chaines) {
            triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, c.getId()).forEach(t -> {
                t.setEnabled(false);
                triggerRepository.save(t);
            });
        }
    }

    private static Instant jour(int j) {
        return LocalDateTime.of(2042, 3, 1, 10, 0).plusDays(j * 3L).atZone(PARIS).toInstant();
    }

    /** Un créneau : création des productions (computeProductions), puis deux crans d'avancement (prêt, lancé). */
    private long[] creneau(int j, int lot) throws Exception {
        int lotAvant = properties.getCreationLot();
        int demAvant = properties.getDemarrageLot();
        properties.setCreationLot(lot);
        properties.setDemarrageLot(lot);
        try {
            Instant t0 = jour(j);
            List<Chain> chaines = preparer(t0, "sleep 2");
            Instant creneau = t0.plusSeconds(60);
            long c0 = commits();
            triggerScheduler.computeProductions(creneau);
            long c1 = commits();
            runScheduler.advance();
            runScheduler.advance();
            long c2 = commits();
            for (Chain c : chaines) {
                List<Production> ps = productionRepository.findByChainIdOrderByDateProductionDesc(c.getId());
                assertThat(ps).as("une production par chaîne").hasSize(1);
                assertThat(ps.get(0).getOccurrence()).isZero();
                assertThat(runRepository.findByProductionId(ps.get(0).getId())).hasSize(1);
            }
            long demarres = chaines.stream().flatMap(c -> productionRepository.findByChainIdOrderByDateProductionDesc(c.getId()).stream())
                    .flatMap(p -> runRepository.findByProductionId(p.getId()).stream())
                    .filter(r -> r.getStatus() == RunStatus.RUNNING || r.getStatus() == RunStatus.DONE_OK).count();
            assertThat(demarres).as("tous les runs démarrés").isEqualTo(CHAINES);
            attendreFin(chaines);
            desactiver(chaines);
            return new long[]{c1 - c0 - 1, c2 - c1 - 1};
        } finally {
            properties.setCreationLot(lotAvant);
            properties.setDemarrageLot(demAvant);
        }
    }

    private void attendreFin(List<Chain> chaines) throws Exception {
        long limite = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < limite) {
            runScheduler.advanceEnChaine();
            boolean fini = chaines.stream().flatMap(c -> productionRepository.findByChainIdOrderByDateProductionDesc(c.getId()).stream())
                    .allMatch(p -> productionRepository.findById(p.getId()).orElseThrow().getStatus() == ProductionStatus.DONE_OK);
            if (fini) {
                return;
            }
            Thread.sleep(300);
        }
        throw new AssertionError("les productions ne se terminent pas");
    }

    @Test
    void commitsParCreneauAvecEtSansLots() throws Exception {
        long[] sans = creneau(0, 1);
        long[] avec = creneau(1, 50);
        System.out.println("COMMITS creation sans lot=" + sans[0] + " avec lots=" + avec[0]
                + " ; demarrage sans lot=" + sans[1] + " avec lots=" + avec[1] + " (pour " + CHAINES + " chaines)");
        assertThat(avec[0]).isLessThan(sans[0]);
        assertThat(avec[1]).isLessThan(sans[1]);
    }

    @Test
    void passagesConcurrentsNeCreentAucunDoublon() throws Exception {
        Instant t0 = jour(2);
        List<Chain> chaines = preparer(t0, "true");
        Instant creneau = t0.plusSeconds(60);
        int fils = 4;
        ExecutorService pool = Executors.newFixedThreadPool(fils);
        CountDownLatch depart = new CountDownLatch(1);
        List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < fils; i++) {
            fs.add(pool.submit(() -> {
                depart.await();
                triggerScheduler.computeProductions(creneau);
                return null;
            }));
        }
        depart.countDown();
        for (var f : fs) {
            f.get();
        }
        pool.shutdown();
        for (Chain c : chaines) {
            List<Production> ps = productionRepository.findByChainIdOrderByDateProductionDesc(c.getId());
            assertThat(ps).as("chaîne %d : aucune production en double", c.getId()).hasSize(1);
            assertThat(runRepository.findByProductionId(ps.get(0).getId())).hasSize(1);
        }
        attendreFin(chaines);
        desactiver(chaines);
    }
}
