package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.Engine;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Voies d'avancement parallèles (#148) : 3 voies en mode réveil, avancées en parallèle par {@link Engine#avancerCiblees()}.
 * Tout se termine, aucun run n'est lancé deux fois, et une dépendante liée à une source d'une autre voie démarre après elle.
 */
@SpringBootTest(properties = "scheduler.avancement-voies=3")
class VoiesParallelesTest {

    @Autowired RunScheduler runScheduler;
    @Autowired Engine engine;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ChainLinkRepository linkRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    @Test
    void troisVoiesEnParalleleSansDoubleLancement() {
        assertThat(runScheduler.voies()).hasSize(3);
        Environment env = new Environment();
        env.setCode("VOIES-" + System.nanoTime());
        env = environmentRepository.save(env);
        List<Long> productions = new ArrayList<>();
        List<Long> runs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            Production p = chaineDeTroisEtapes(env, "c" + i, ProductionStatus.RUNNING, runs);
            productions.add(p.getId());
        }
        // lien : la dépendante (PENDING) attend la fin de la source ; ids consécutifs = voies différentes
        Production source = chaineDeTroisEtapes(env, "source", ProductionStatus.RUNNING, runs);
        Production dependante = chaineDeTroisEtapes(env, "dependante", ProductionStatus.PENDING, runs);
        linkRepository.save(new ChainLink(source.getChain().getId(), dependante.getChain().getId(), DependencyCondition.ON_SUCCESS));
        productions.add(source.getId());
        productions.add(dependante.getId());
        Set<Long> voiesUtilisees = new HashSet<>();
        productions.forEach(id -> voiesUtilisees.add(Math.floorMod(id, 3L)));
        assertThat(voiesUtilisees).as("productions réparties sur les trois voies").hasSize(3);

        runScheduler.surReveilCible(() -> { });
        try {
            long fin = System.currentTimeMillis() + 20_000;
            while (System.currentTimeMillis() < fin && !toutTermine(runs)) {
                // en production, ReveilMoteur signale chaque fin ; ici on resignale tout à chaque tour
                runScheduler.cibler(productions);
                engine.avancerCiblees();
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            runScheduler.surReveilCible(null);
            while (runScheduler.aDesCibles()) {
                engine.avancerCiblees();
            }
        }
        for (Long id : runs) {
            Run r = runRepository.findById(id).orElseThrow();
            assertThat(r.getStatus()).as("run " + id).isEqualTo(RunStatus.DONE_OK);
            assertThat(r.getAttempt()).as("run " + id + " lancé une seule fois").isEqualTo(1);
        }
        Run premiereDependante = runRepository.findByProductionId(dependante.getId()).stream()
                .min(java.util.Comparator.comparing(Run::getStartedAt)).orElseThrow();
        Instant finSource = productionRepository.findById(source.getId()).orElseThrow().getEndedAt();
        assertThat(finSource).isNotNull();
        assertThat(premiereDependante.getStartedAt()).as("la dépendante part après la fin de sa source").isAfterOrEqualTo(finSource);
    }

    private boolean toutTermine(List<Long> runs) {
        return runRepository.findAllById(runs).stream().allMatch(r -> r.getStatus() == RunStatus.DONE_OK);
    }

    /** A -> B -> C, étapes SIMULE de durée 0 ; runs WAITING. */
    private Production chaineDeTroisEtapes(Environment env, String nom, ProductionStatus statut, List<Long> runs) {
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName(nom + "-" + env.getCode());
        chain = chainRepository.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.now());
        p.setStatus(statut);
        if (statut == ProductionStatus.RUNNING) {
            p.setStartedAt(Instant.now());
        }
        p = productionRepository.save(p);
        ChainStep precedente = null;
        for (String e : List.of("A", "B", "C")) {
            Job j = new Job();
            j.setChainId(chain.getId());
            j.setName(nom + e + System.nanoTime());
            j.setType(JobType.SIMULE);
            j.setTaskPayload("{\"dureeMs\":0}");
            j = jobRepository.save(j);
            ChainStep s = new ChainStep();
            s.setChain(chain);
            s.setJob(j);
            s.setName(e);
            s = stepRepository.save(s);
            if (precedente != null) {
                ChainDependency d = new ChainDependency();
                d.setStep(s);
                d.setDependsOnStep(precedente);
                d.setCondition(DependencyCondition.ON_SUCCESS);
                dependencyRepository.save(d);
            }
            Run r = new Run();
            r.setProduction(p);
            r.setJob(j);
            r.setChainStep(s);
            r.setStatus(RunStatus.WAITING);
            r.setAttempt(0);
            r.setScheduledAt(Instant.now());
            runs.add(runRepository.save(r).getId());
            precedente = s;
        }
        return p;
    }
}
