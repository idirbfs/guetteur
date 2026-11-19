package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.executors.HttpExecutor;
import com.homelab.app.scheduler.run.executors.ShellExecutor;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Course opérateur / moteur : le run lu par le moteur est encore PENDING, mais un opérateur l'a
 * passé en ABORTED avant le CAS PENDING -> RUNNING. L'exécuteur ne doit alors rien lancer.
 */
@SpringBootTest
class DispatchGuardTest {

    @Autowired ShellExecutor shellExecutor;
    @Autowired HttpExecutor httpExecutor;
    @Autowired RunRepository runRepository;
    @Autowired RunStateService runState;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;

    @Test
    void runAbortePendantLeDispatchNeLancePasLeShell() throws Exception {
        Path temoin = Files.createTempFile("dispatch-guard", ".txt");
        Files.delete(temoin);
        Run perime = runPendingPuisAborte("GUARD-SHELL", JobType.SHELL, "touch " + temoin);

        shellExecutor.dispatch(perime);
        Thread.sleep(1500);

        assertThat(temoin).as("le script d'un run ABORTED ne doit jamais s'exécuter").doesNotExist();
        assertThat(runRepository.findById(perime.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.ABORTED);
    }

    @Test
    void runAbortePendantLeDispatchNAppellePasHttp() throws Exception {
        AtomicInteger appels = new AtomicInteger();
        HttpServer serveur = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serveur.createContext("/", ex -> {
            appels.incrementAndGet();
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        serveur.start();
        try {
            String url = "http://127.0.0.1:" + serveur.getAddress().getPort() + "/";
            Run perime = runPendingPuisAborte("GUARD-HTTP", JobType.HTTP, url);

            httpExecutor.dispatch(perime);
            Thread.sleep(1500);

            assertThat(appels.get()).as("l'appel HTTP d'un run ABORTED ne doit jamais partir").isZero();
            assertThat(runRepository.findById(perime.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.ABORTED);
        } finally {
            serveur.stop(0);
        }
    }

    /** Renvoie le run tel que le moteur l'a lu (PENDING), alors qu'il est ABORTED en base. */
    private Run runPendingPuisAborte(String code, JobType type, String payload) throws IOException {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);

        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);

        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(type);
        job.setTaskPayload(payload);
        job = jobRepository.save(job);

        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);

        Run run = new Run();
        run.setProduction(prod);
        run.setJob(job);
        run.setStatus(RunStatus.PENDING);
        run.setAttempt(0);
        run = runRepository.save(run);

        // l'opérateur passe le run en ABORTED après la lecture du moteur
        assertThat(runState.casRun(run.getId(), RunStatus.PENDING, RunStatus.ABORTED)).isTrue();
        return run; // l'objet en mémoire est toujours PENDING
    }
}
