package com.homelab.app.execution.moteur;

import com.homelab.app.domain.*;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mode redis (magasin en mémoire), vrai exécuteur SIMULE : A puis B sont lancés, se terminent par le chemin des exécuteurs
 * (RunStateService -> GardeRedis), B part à la fin de A, la production est clôturée, et rien n'est écrit dans la table run.
 */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class MoteurRedisFinsTest {

    @Autowired MoteurRedis moteur;
    @Autowired MagasinExecutions magasin;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired RunRepository runs;

    private Job job(Chain c, String nom) {
        Job job = new Job();
        job.setChainId(c.getId());
        job.setName(nom);
        job.setType(JobType.SIMULE);
        job.setTaskPayload("{\"dureeMs\":50}");
        return jobs.save(job);
    }

    private ChainStep etape(Chain c, Job j, String nom) {
        ChainStep e = new ChainStep();
        e.setChain(c);
        e.setJob(j);
        e.setName(nom);
        return etapes.save(e);
    }

    @Test
    void unJobSimuleSeTermineEtLaProductionSeCloture() throws Exception {
        Environment env = new Environment();
        env.setCode("MFINS");
        env = environments.save(env);
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName("chaine-fins");
        c = chaines.save(c);
        Job ja = job(c, "a");
        Job jb = job(c, "b");
        ChainStep a = etape(c, ja, "etape-a");
        ChainStep b = etape(c, jb, "etape-b");
        ChainDependency dep = new ChainDependency();
        dep.setStep(b);
        dep.setDependsOnStep(a);
        dep.setCondition(DependencyCondition.ON_SUCCESS);
        dependances.save(dep);
        long avant = runs.count();

        long p = 1_000_000_400_000L;
        long ra = p + 1;
        long rb = p + 2;
        magasin.creerProduction(new EtatProduction(p, c.getId(), LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING,
                        c.getVersion().intValue(), null),
                List.of(new EtatRun(ra, p, a.getId(), ja.getId(), JobType.SIMULE, RunStatus.WAITING, 0, null, null, null, null,
                                null, false, null),
                        new EtatRun(rb, p, b.getId(), jb.getId(), JobType.SIMULE, RunStatus.WAITING, 0, null, null, null, null,
                                null, false, null)));

        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite
                && magasin.production(p).orElseThrow().statut() != ProductionStatus.DONE_OK) {
            moteur.cycle();
            Thread.sleep(50);
        }

        assertThat(magasin.production(p).orElseThrow().statut()).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(magasin.run(p, ra).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        assertThat(magasin.run(p, rb).orElseThrow().statut()).isEqualTo(RunStatus.DONE_OK);
        // B n'a démarré qu'après la fin de A
        assertThat(magasin.run(p, rb).orElseThrow().debut()).isAfterOrEqualTo(magasin.run(p, ra).orElseThrow().fin());
        assertThat(magasin.nombreProductionsActives(c.getId())).isZero();
        assertThat(magasin.aArchiver()).contains(p);
        assertThat(runs.count()).isEqualTo(avant);
    }
}
