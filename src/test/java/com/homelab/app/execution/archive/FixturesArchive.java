package com.homelab.app.execution.archive;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.securite.CatalogueDroits;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Configuration de test de l'archive : un environnement, une chaîne, un job et une étape par appel. */
@Component
public class FixturesArchive {

    private static final AtomicInteger SEQ = new AtomicInteger();
    /** Identifiants explicites de productions et de runs : plage propre à ces tests, loin des identités de la base. */
    private static final AtomicLong IDS = new AtomicLong(1_000_000_900_000L);

    @Autowired EnvironmentRepository environnements;
    @Autowired ChainRepository chaines;
    @Autowired CatalogueDroits catalogue;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;

    public record Contexte(Environment environnement, Chain chaine, Job job, ChainStep etape) {
    }

    public static long id() {
        return IDS.incrementAndGet();
    }

    public Contexte contexte(String prefixe) {
        String code = prefixe + SEQ.incrementAndGet() + "_" + System.nanoTime();
        Environment env = new Environment();
        env.setCode(code);
        env = environnements.save(env);
        catalogue.environnementCree(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + code);
        chain = chaines.save(chain);
        catalogue.chaineCreee(chain);
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobs.save(job);
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName("S");
        s = etapes.save(s);
        return new Contexte(env, chain, job, s);
    }
}
