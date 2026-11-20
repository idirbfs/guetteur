package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Coût d'une passe d'avancement : le nombre de requêtes SQL ne doit pas croître avec (étapes en attente × dépendances de la
 * chaîne). Sur une chaîne de 200 étapes et 112 dépendances, la passe relisait toutes les dépendances de la chaîne (avec leurs
 * entités liées) pour chaque étape WAITING, soit des dizaines de milliers de requêtes et une passe de ~30 s : les
 * attentes mesurées entre états venaient de là.
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class CoutPasseMoteurTest {

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired EntityManagerFactory entityManagerFactory;

    @Test
    void lePasseNeRelitPasLesDependancesPourChaqueEtapeEnAttente() {
        int racines = 40;
        int dependants = 40;
        Production prod = chaine(racines, dependants);
        // la base de test est partagée : les productions actives laissées par d'autres tests feraient aussi leur passe
        productionRepository.findByStatusIn(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING)).stream()
                .filter(p -> !p.getId().equals(prod.getId()))
                .forEach(p -> {
                    p.setStatus(ProductionStatus.ABORTED);
                    productionRepository.save(p);
                });
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        attendreLeCalme(stats);
        stats.clear();

        runScheduler.advance();

        long requetes = stats.getPrepareStatementCount();
        // chaque dépendant (2 prérequis) quitte WAITING (promu PENDING puis, démarré par lot, lancé dans la même passe)
        assertThat(runRepository.findByProductionId(prod.getId()).stream().filter(r -> r.getStatus() != RunStatus.WAITING).count())
                .isEqualTo(racines + dependants);
        // une poignée de requêtes (46 mesurées), indépendante de racines x dépendants ; l'ancien code en émettait 3 606.
        // Les dépendants promus sont aussi lancés dans cette passe : ~4,5 requêtes par lancement (227 mesurées au total)
        assertThat(requetes).as("requêtes d'une passe sur 80 étapes").isLessThan(100L + 5L * dependants);
    }

    @Test
    void lesProductionsSansTravailNeSontNiLuesNiTraitees() {
        // 45 productions dont les 20 runs sont des SHELL en cours (leur fin arrive par événement) + 5 productions avec du travail
        List<Production> oisives = new ArrayList<>();
        for (int i = 0; i < 45; i++) { oisives.add(enCours(20)); }
        List<Production> occupees = new ArrayList<>();
        for (int i = 0; i < 5; i++) { occupees.add(chaine(10, 10)); }
        productionRepository.findByStatusIn(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING)).stream()
                .filter(p -> oisives.stream().noneMatch(o -> o.getId().equals(p.getId()))
                        && occupees.stream().noneMatch(o -> o.getId().equals(p.getId())))
                .forEach(p -> { p.setStatus(ProductionStatus.ABORTED); productionRepository.save(p); });
        var stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        attendreLeCalme(stats);
        stats.clear();

        runScheduler.advance();

        long requetes = stats.getPrepareStatementCount();
        long runsLus = stats.getEntityStatistics(Run.class.getName()).getLoadCount() + stats.getEntityStatistics(Run.class.getName()).getFetchCount();
        // les 5 productions occupées voient leurs dépendants quitter WAITING ; les 45 autres ne sont pas relues
        assertThat(occupees.stream().flatMap(p -> runRepository.findByProductionId(p.getId()).stream())
                .filter(r -> r.getStatus() == RunStatus.WAITING).count()).isZero();
        assertThat(oisives.stream().flatMap(p -> runRepository.findByProductionId(p.getId()).stream())
                .allMatch(r -> r.getStatus() == RunStatus.RUNNING)).isTrue();
        // 64 mesurées dont ~50 pour les 50 transitions, puis ~3,2 par lancement des 50 dépendants dans la même passe (222 au
        // total) ; l'ancien parcours : plus de 250 avant même les transitions. Les oisives sont gardées par runsLus ci-dessous
        assertThat(requetes).as("requêtes d'une passe sur 50 productions dont 45 sans travail").isLessThan(100L + 4L * 50);
        // + une lecture par dépendant lancé dans la même passe (50) ; les 900 runs des oisives ne sont jamais lus
        assertThat(runsLus).as("seuls les runs des productions occupées sont lus").isLessThanOrEqualTo(5L * 20 + 50);
    }

    /**
     * Les statistiques Hibernate sont globales : les SHELL lancés par un test précédent de la classe finissent dans d'autres
     * threads et leurs lectures de runs seraient comptées dans la passe mesurée. On attend 300 ms sans lecture de run
     * (10 s au plus) avant de mesurer.
     */
    private static void attendreLeCalme(org.hibernate.stat.Statistics stats) {
        long limite = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < limite) {
            stats.clear();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            var runs = stats.getEntityStatistics(Run.class.getName());
            if (runs.getLoadCount() + runs.getFetchCount() == 0) {
                return;
            }
        }
    }

    /** Production dont les `n` runs sont des SHELL RUNNING (leur fin n'est pas à interroger). */
    private Production enCours(int n) {
        Production prod = chaine(n, 0);
        runRepository.findByProductionId(prod.getId()).forEach(r -> {
            r.setStatus(RunStatus.RUNNING);
            r.setStartedAt(Instant.now());
            runRepository.save(r);
        });
        return prod;
    }

    /** `racines` étapes DONE_OK, puis `dependants` étapes WAITING qui dépendent chacune de deux racines. */
    private Production chaine(int racines, int dependants) {
        String code = "COUT-" + SEQUENCE.incrementAndGet();
        Environment app = new Environment();
        app.setCode(code);
        app = environmentRepository.save(app);
        Chain chain = new Chain();
        chain.setEnvironment(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        List<Job> jobs = new ArrayList<>();
        for (int i = 0; i < racines + dependants; i++) {
            Job job = new Job();
            job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
            job.setName("job-" + code + "-" + i);
            job.setType(JobType.SHELL);
            job.setTaskPayload("true");
            jobs.add(jobRepository.save(job));
        }
        List<ChainStep> etapes = new ArrayList<>();
        for (int i = 0; i < racines + dependants; i++) {
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(jobs.get(i));
            s.setName("E" + i);
            etapes.add(chainStepRepository.save(s));
        }
        for (int d = 0; d < dependants; d++) {
            for (int k = 0; k < 2; k++) {
                ChainDependency dep = new ChainDependency();
                dep.setStep(etapes.get(racines + d));
                dep.setDependsOnStep(etapes.get((d + k) % racines));
                dep.setCondition(DependencyCondition.ON_SUCCESS);
                dependencyRepository.save(dep);
            }
        }
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        for (int i = 0; i < racines + dependants; i++) {
            Run r = new Run();
            r.setProduction(prod);
            r.setJob(jobs.get(i));
            r.setChainStep(etapes.get(i));
            r.setStatus(i < racines ? RunStatus.DONE_OK : RunStatus.WAITING);
            r.setAttempt(0);
            runRepository.save(r);
        }
        return prod;
    }
}
