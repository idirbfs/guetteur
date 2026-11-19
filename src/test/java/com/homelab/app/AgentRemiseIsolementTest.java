package com.homelab.app;

import com.homelab.app.agent.AgentRegistry;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.RemiseDesRuns;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.VariableService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Un run dont la préparation du {@code LANCER} lève une exception inattendue (ici la résolution des variables) ne
 * bloque ni les runs suivants de l'agent, ni la remise à la relecture suivante.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "scheduler.agents.relecture-ms=3600000")
@Import(AgentRemiseIsolementTest.VariablesPiegees.class)
class AgentRemiseIsolementTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    static final String MARQUE = "PIEGE";

    /** Variables dont la résolution lève pour les chaînes marquées {@link #MARQUE}. */
    @TestConfiguration
    static class VariablesPiegees {
        @Bean
        @Primary
        VariableService variablesPiegees(VariableRepository repository) {
            return new VariableService(repository) {
                @Override
                public Map<String, String> resolve(Run run) {
                    if (run.getProduction().getChain().getName().contains(MARQUE)) {
                        throw new IllegalStateException("variables illisibles (test)");
                    }
                    return super.resolve(run);
                }

                /** Un run piégé dans le paquet fait échouer le lot : la remise retombe sur la résolution run par run. */
                @Override
                public Map<Long, Map<String, String>> resolveLot(java.util.Collection<Run> lot) {
                    lot.forEach(this::resolve);
                    return super.resolveLot(lot);
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentRegistry registre;
    @Autowired RemiseDesRuns remise;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
    }

    @Test
    void unRunEnErreurNeBloquePasLesSuivants() throws Exception {
        String nom = "isolement-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        AgentService.AgentCree cree = agentService.creer(nom, null, null, "test");
        Long agentId = cree.agent().getId();
        Job job = jobAgent(agentId);
        Run piege = runPending(job, MARQUE);
        Run sain = runPending(job, "SAIN");

        FauxAgent fa = FauxAgent.connecter(port, cree.jeton());
        ouverts.add(fa);
        fa.envoyer(new MessageAgent.Bonjour(nom, "1.0.0", 1, "21.0.5", "Linux 6.1", "hote", Instant.now(),
                List.of(), List.of()));
        fa.attendre(MessageAgent.Bienvenue.class, DELAI);
        // la remise du BONJOUR passe d'abord sur le run piégé : le run sain doit partir quand même
        MessageAgent.Lancer lancer = fa.attendre(MessageAgent.Lancer.class, DELAI);
        assertThat(lancer.runId()).isEqualTo(sain.getId());
        assertThat(runs.statutDe(piege.getId())).isEqualTo(RunStatus.PENDING);

        // la relecture suivante repasse sur le run piégé sans lever ni bloquer
        remise.relire();
        assertThat(runs.statutDe(piege.getId())).isEqualTo(RunStatus.PENDING);
    }

    private Job jobAgent(Long agentId) {
        Application app = new Application();
        app.setCode("ISO" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App isolement agents");
        app = applications.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chains, app));
        job.setName("job-isolement-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setTaskPayload("{\"script\": \"/opt/scripts/x.sh\"}");
        job.setAgent(agents.findById(agentId).orElseThrow());
        return jobs.save(job);
    }

    private Run runPending(Job job, String marque) {
        Chain chain = new Chain();
        chain.setApplication(JobsDeTest.applicationDe(chains, job));
        chain.setName("chaine-" + marque + "-" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        chain = chains.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.of(2037, 1, 1).plusDays(SEQ.incrementAndGet()));
        p.setStatus(ProductionStatus.RUNNING);
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runs.save(r);
    }
}
