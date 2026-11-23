package com.homelab.app.execution.moteur;

import com.homelab.app.domain.*;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.LeaseService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Mode redis (magasin en mémoire), vrai exécuteur SIMULE : le run est lancé sans aucune écriture dans la table run. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class MoteurRedisSimuleTest {

    @Autowired MoteurRedis moteur;
    @Autowired MagasinExecutions magasin;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;
    @Autowired RunRepository runs;
    @Autowired LeaseService lease;

    @Test
    void unJobSimuleEstLanceSansEcrireEnBase() {
        Environment env = new Environment();
        env.setCode("MSIM");
        env = environments.save(env);
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName("chaine-simule");
        c = chaines.save(c);
        Job job = new Job();
        job.setChainId(c.getId());
        job.setName("simule");
        job.setType(JobType.SIMULE);
        job.setTaskPayload("{\"dureeMs\":60000}");
        job = jobs.save(job);
        ChainStep etape = new ChainStep();
        etape.setChain(c);
        etape.setJob(job);
        etape.setName("etape");
        etape = etapes.save(etape);
        long avant = runs.count();

        long p = 1_000_000_300_000L;
        long r = p + 1;
        magasin.creerProduction(new EtatProduction(p, c.getId(), LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING,
                        c.getVersion().intValue(), null),
                List.of(new EtatRun(r, p, etape.getId(), job.getId(), JobType.SIMULE, RunStatus.WAITING, 0, null, null, null,
                        null, null, false, null)));

        moteur.cycle();

        EtatRun lu = magasin.run(p, r).orElseThrow();
        assertThat(lu.statut()).isEqualTo(RunStatus.RUNNING);
        assertThat(lu.tentative()).isEqualTo(1);
        assertThat(lu.instance()).isEqualTo(lease.instanceId());
        assertThat(runs.count()).isEqualTo(avant);
        assertThat(runs.findByProductionId(p)).isEmpty();
    }
}
