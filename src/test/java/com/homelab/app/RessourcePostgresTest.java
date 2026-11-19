package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.RessourceType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RessourceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Acquisition des jetons sous concurrence sur un vrai PostgreSQL : des fils concurrents jouent le rôle de répliques
 * distinctes (même base, aucune mémoire partagée avec le moteur). La capacité n'est jamais dépassée et l'ordre global
 * des verrous (id de ressource croissant) exclut l'interblocage.
 */
class RessourcePostgresTest extends AbstractPostgresTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired RessourceService ressourceService;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RessourceRepository ressourceRepository;
    @Autowired JobRessourceRepository jobRessourceRepository;
    @Autowired RessourceJetonRepository jetonRepository;

    @Test
    void unQuotaDeTroisNEstJamaisDepasseParDixAcquisitionsConcurrentes() throws Exception {
        Scene s = scene();
        Ressource q = ressource(s, RessourceType.QUOTA, 3);
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            runs.add(runPending(s, job(s, "j" + i, q)));
        }

        int acquis = acquerirEnParallele(runs);

        assertThat(acquis).isEqualTo(3);
        assertThat(jetonRepository.utilise(q.getId())).isEqualTo(3);
    }

    @Test
    void deuxRessourcesDemandeesDansDesOrdresOpposesNeSInterbloquentPas() throws Exception {
        Scene s = scene();
        Ressource a = ressource(s, RessourceType.MUTEX, 1);
        Ressource b = ressource(s, RessourceType.MUTEX, 1);
        List<Run> runs = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            // la moitié déclare (a, b), l'autre (b, a) : l'ordre d'acquisition est celui des ids, pas celui de la déclaration
            runs.add(runPending(s, i % 2 == 0 ? job(s, "j" + i, a, b) : job(s, "j" + i, b, a)));
        }

        int acquis = acquerirEnParallele(runs);

        assertThat(acquis).as("tout ou rien : un seul run obtient les deux mutex").isEqualTo(1);
        assertThat(jetonRepository.utilise(a.getId())).isEqualTo(1);
        assertThat(jetonRepository.utilise(b.getId())).isEqualTo(1);
    }

    @Test
    void lesJetonsPersistentEtLeBalayageLesRendApresLaFinDesRuns() throws Exception {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Run r = runPending(s, job(s, "a", m));
        assertThat(ressourceService.acquerir(r).ok()).isTrue();
        // « redémarrage » : un nouvel appel (autre réplique) voit le jeton et ne le reprend pas
        assertThat(ressourceService.acquerir(r).ok()).isTrue();
        assertThat(jetonRepository.utilise(m.getId())).isEqualTo(1);
        Run autre = runPending(s, job(s, "b", m));
        assertThat(ressourceService.acquerir(autre).ok()).isFalse();

        // le run détenteur a fini sans libération (crash entre la fin et l'appel) : le balayage libère
        runPostgresFin(r);
        ressourceService.balayer();

        assertThat(ressourceService.acquerir(autre).ok()).isTrue();
    }

    private void runPostgresFin(Run r) {
        Run frais = runRepository.findById(r.getId()).orElseThrow();
        frais.setStatus(RunStatus.DONE_OK);
        runRepository.saveAndFlush(frais);
    }

    private int acquerirEnParallele(List<Run> runs) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(runs.size());
        CyclicBarrier depart = new CyclicBarrier(runs.size());
        AtomicInteger ok = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Run run : runs) {
                futures.add(pool.submit(() -> {
                    depart.await();
                    if (ressourceService.acquerir(run).ok()) {
                        ok.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS); // une exception (interblocage, délai de verrou) échoue le test
            }
        } finally {
            pool.shutdownNow();
        }
        return ok.get();
    }

    // ---- fabrique ----

    private record Scene(Application app, Chain chain, Production prod) {
    }

    private Scene scene() {
        String code = "RPG-" + SEQ.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        return new Scene(app, chain, prod);
    }

    private Ressource ressource(Scene s, RessourceType type, int capacite) {
        Ressource r = new Ressource();
        r.setEnvironment(s.chain.getEnvironment());
        r.setName("res-" + SEQ.incrementAndGet());
        r.setType(type);
        r.setCapacite(capacite);
        return ressourceRepository.save(r);
    }

    private Job job(Scene s, String nom, Ressource... ressources) {
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, s.app));
        j.setName(nom + "-" + SEQ.incrementAndGet());
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j = jobRepository.save(j);
        for (Ressource r : ressources) {
            jobRessourceRepository.save(new JobRessource(j.getId(), r.getId(), 1));
        }
        return j;
    }

    private Run runPending(Scene s, Job job) {
        Run r = new Run();
        r.setProduction(s.prod);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runRepository.save(r);
    }
}
