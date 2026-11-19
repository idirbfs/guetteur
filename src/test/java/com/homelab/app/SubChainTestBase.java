package com.homelab.app;

import com.homelab.app.domain.Application;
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
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.run.RunScheduler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Outillage des tests de sous-chaînes : applications, chaînes, étapes SHELL ou SUB_CHAIN, productions créées
 * comme le fait le moteur, et boucle d'avancement (le tick est désactivé en tests).
 */
@SpringBootTest
@AutoConfigureMockMvc
abstract class SubChainTestBase {

    @Autowired protected ApplicationRepository applicationRepository;
    @Autowired protected ChainRepository chainRepository;
    @Autowired protected ChainStepRepository stepRepository;
    @Autowired protected ChainDependencyRepository dependencyRepository;
    @Autowired protected JobRepository jobRepository;
    @Autowired protected ProductionRepository productionRepository;
    @Autowired protected RunRepository runRepository;
    @Autowired protected AuditLogRepository auditRepository;
    @Autowired protected RunScheduler runScheduler;
    @Autowired protected OperatorService operatorService;

    protected static final LocalDate DATE = LocalDate.of(2031, 3, 14);

    protected Application app(String code) {
        Application a = new Application();
        a.setCode(code);
        a.setName(code);
        return applicationRepository.save(a);
    }

    protected Chain chain(Application app, String nom) {
        Chain c = new Chain();
        c.setApplication(app);
        c.setName(nom);
        return chainRepository.save(c);
    }

    protected ChainStep shell(Chain chain, String nom, String commande) {
        return etape(chain, nom, JobType.SHELL, commande, 0, 60);
    }

    /** Étape SUB_CHAIN vers {@code cible} (par id), même date de production. */
    protected ChainStep sub(Chain chain, String nom, Chain cible) {
        return etape(chain, nom, JobType.SUB_CHAIN, payload(cible), 0, 60);
    }

    protected ChainStep sub(Chain chain, String nom, String payload) {
        return etape(chain, nom, JobType.SUB_CHAIN, payload, 0, 60);
    }

    protected ChainStep etape(Chain chain, String nom, JobType type, String payload, int retry, int delaiRetry) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, chain.getApplication()));
        job.setChainId(chain.getId()); // propriétaire : les droits d'un job se jugent sur sa chaîne
        job.setName(chain.getName() + "-" + nom);
        job.setType(type);
        job.setTaskPayload(payload);
        job.setRetryCount(retry);
        job.setRetryDelaySeconds(delaiRetry);
        job = jobRepository.save(job);
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName(nom);
        s.setOrderHint(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId()).size());
        return stepRepository.save(s);
    }

    protected static String payload(Chain cible) {
        return "{\"chainId\": " + cible.getId() + "}";
    }

    protected static String payload(Chain cible, int decalage) {
        return "{\"chainId\": " + cible.getId() + ", \"offsetDays\": " + decalage + "}";
    }

    protected void dep(ChainStep step, ChainStep prerequis) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(DependencyCondition.ON_SUCCESS);
        dependencyRepository.save(d);
    }

    /** Production PENDING avec un run WAITING par étape active : ce que crée le moteur pour un déclencheur. */
    protected Production produire(Chain chain, LocalDate date) {
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(date);
        p.setStatus(ProductionStatus.PENDING);
        p = productionRepository.save(p);
        for (ChainStep s : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())) {
            run(p, s, RunStatus.WAITING);
        }
        return p;
    }

    protected Production productionTerminee(Chain chain, LocalDate date, ProductionStatus statut) {
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(date);
        p.setStatus(statut);
        p.setStartedAt(Instant.now().minusSeconds(120));
        p.setEndedAt(Instant.now().minusSeconds(60));
        return productionRepository.save(p);
    }

    protected Run run(Production p, ChainStep s, RunStatus statut) {
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(s.getJob());
        r.setStatus(statut);
        r.setAttempt(statut == RunStatus.WAITING || statut == RunStatus.PENDING ? 0 : 1);
        r.setScheduledAt(Instant.now());
        if (statut != RunStatus.WAITING && statut != RunStatus.PENDING) {
            r.setStartedAt(Instant.now().minusSeconds(30));
        }
        if (statut == RunStatus.DONE_OK || statut == RunStatus.DONE_KO) {
            r.setEndedAt(Instant.now().minusSeconds(10));
        }
        return runRepository.save(r);
    }

    protected Run runDe(Production p, ChainStep s) {
        return runRepository.findByProductionIdAndChainStepId(p.getId(), s.getId()).get(0);
    }

    protected Production relire(Production p) {
        return productionRepository.findById(p.getId()).orElseThrow();
    }

    protected Production fille(Chain chain, LocalDate date) {
        return productionRepository.findByChainIdAndDateProduction(chain.getId(), date).orElseThrow();
    }

    protected ProductionStatus statut(Production p) {
        return relire(p).getStatus();
    }

    /** Fait avancer le moteur jusqu'à ce que la condition soit vraie (échec si elle ne l'est pas au bout de 30 s). */
    protected void avancerJusqua(String attendu, BooleanSupplier condition) throws InterruptedException {
        long limite = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < limite) {
            runScheduler.advance();
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Condition non atteinte en 30 s : " + attendu);
    }

    protected void avancerJusquaFin(Production p) throws InterruptedException {
        avancerJusqua("production " + p.getId() + " terminée", () -> {
            ProductionStatus s = statut(p);
            return s == ProductionStatus.DONE_OK || s == ProductionStatus.DONE_KO || s == ProductionStatus.ABORTED;
        });
    }

    protected List<Production> productionsDe(Chain chain) {
        return productionRepository.findByChainIdOrderByDateProductionDesc(chain.getId());
    }
}
