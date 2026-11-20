package com.homelab.app.runs;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

/** Fabrique de runs pour les tests de la page Runs (une application, une chaîne, un job par appel). */
@Component
class FixturesRuns {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chains;
    @Autowired com.homelab.app.securite.CatalogueDroits catalogue;
    @Autowired ChainStepRepository steps;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    record Contexte(Environment environnement, Chain chaine, Job job, ChainStep etape) {
    }

    Contexte contexte(String prefixe, JobType type) {
        String code = prefixe + SEQ.incrementAndGet() + "_" + System.nanoTime();
        Environment app = new Environment();
        app.setCode(code);
        app = environmentRepository.save(app);
        catalogue.environnementCree(app); // droits de l'environnement (profil ADMIN inclus)
        Chain chain = new Chain();
        chain.setEnvironment(app);
        chain.setName("chaine-" + code);
        chain = chains.save(chain);
        catalogue.chaineCreee(chain);
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-" + code);
        job.setType(type);
        job.setTaskPayload("true");
        job = jobs.save(job);
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName("S");
        s = steps.save(s);
        return new Contexte(app, chain, job, s);
    }

    Run run(Contexte c, RunStatus statut) {
        Production prod = new Production();
        prod.setChain(c.chaine());
        prod.setDateProduction(LocalDate.of(2040, 1, 1).plusDays(SEQ.incrementAndGet()));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productions.save(prod);
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(c.job());
        r.setChainStep(c.etape());
        r.setStatus(statut);
        r.setAttempt(statut == RunStatus.WAITING || statut == RunStatus.PENDING ? 0 : 1);
        return runs.saveAndFlush(r);
    }
}
