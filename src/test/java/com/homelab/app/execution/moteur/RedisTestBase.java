package com.homelab.app.execution.moteur;

import com.homelab.app.JobsDeTest;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.creation.RegistreProductions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Outillage des tests Spring du moteur Redis (magasin en mémoire, exécuteur SHELL réel) : applications, chaînes, étapes,
 * productions créées par le registre comme le fait le déclencheur, boucle de cycles du moteur. Aucune ligne n'est écrite dans
 * les tables {@code production} et {@code run}.
 */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
abstract class RedisTestBase {

    /** Jour futur : un prédécesseur sans production y attend (la date n'est pas passée). */
    protected static final LocalDate DATE = LocalDate.of(2031, 3, 14);
    /** Jour passé : un prédécesseur sans production y fait sauter la production. */
    protected static final LocalDate PASSE = LocalDate.of(2020, 1, 15);

    @Autowired protected MoteurRedis moteur;
    @Autowired protected MagasinExecutions magasin;
    @Autowired protected RegistreProductions registre;
    @Autowired protected ClockService clock;
    @Autowired protected EnvironmentRepository environments;
    @Autowired protected ChainRepository chaines;
    @Autowired protected ChainStepRepository etapes;
    @Autowired protected ChainDependencyRepository dependances;
    @Autowired protected ChainLinkRepository liens;
    @Autowired protected JobRepository jobs;
    @Autowired protected ProductionRepository productions;
    @Autowired protected RunRepository runs;
    @Autowired protected org.springframework.transaction.support.TransactionTemplate tx;

    protected Environment env(String code) {
        Environment e = new Environment();
        e.setCode(code);
        return environments.save(e);
    }

    protected Chain chaine(Environment env, String nom) {
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName(nom);
        return chaines.save(c);
    }

    protected ChainStep shell(Chain c, String nom, String commande) {
        return etape(c, nom, JobType.SHELL, commande, 0, 1);
    }

    protected ChainStep sub(Chain c, String nom, Chain cible) {
        return etape(c, nom, JobType.SUB_CHAIN, payload(cible, 0), 0, 1);
    }

    protected ChainStep etape(Chain c, String nom, JobType type, String payload, int retry, int delaiRetry) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chaines, c.getEnvironment()));
        job.setChainId(c.getId());
        job.setName(c.getName() + "-" + nom);
        job.setType(type);
        job.setTaskPayload(payload);
        job.setRetryCount(retry);
        job.setRetryDelaySeconds(delaiRetry);
        job = jobs.save(job);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName(nom);
        s.setOrderHint(etapes.findByChainIdOrderByOrderHintAscNameAsc(c.getId()).size());
        return etapes.save(s);
    }

    protected static String payload(Chain cible, int decalage) {
        return "{\"chainId\": " + cible.getId() + ", \"offsetDays\": " + decalage + "}";
    }

    protected void dep(ChainStep step, ChainStep prerequis) {
        ChainDependency d = new ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(DependencyCondition.ON_SUCCESS);
        dependances.save(d);
    }

    /** Production PENDING dans le magasin (un run WAITING par étape), occurrence 0. */
    protected long produire(Chain c, LocalDate date) {
        return tx.execute(st -> registre.creer(c, date, 0, clock.now(), clock.now()).getId());
    }

    protected ProductionStatus statut(long production) {
        return magasin.production(production).orElseThrow().statut();
    }

    protected EtatRun runDe(long production, ChainStep etape) {
        return magasin.runs(production).stream().filter(r -> r.etapeId() == etape.getId()).findFirst().orElseThrow();
    }

    /** Production (la dernière occurrence) d'une chaîne pour une date, lue dans le magasin. */
    protected Optional<EtatProduction> fille(Chain c, LocalDate date) {
        var occ = magasin.derniereOccurrence(c.getId(), date);
        if (occ.isEmpty()) {
            return Optional.empty();
        }
        var id = magasin.idProduction(c.getId(), date, occ.getAsInt());
        return id.isPresent() ? magasin.production(id.getAsLong()) : Optional.empty();
    }

    /** Cycles du moteur jusqu'à ce que la production soit terminée (15 s au plus). */
    protected void avancerJusquaFin(long production) throws Exception {
        long limite = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < limite) {
            ProductionStatus st = statut(production);
            if (st != ProductionStatus.PENDING && st != ProductionStatus.RUNNING) {
                return;
            }
            moteur.cycle();
            Thread.sleep(30);
        }
    }

    /** Cycles pendant {@code ms} millisecondes (pour constater qu'une production n'avance pas). */
    protected void avancerPendant(long ms) throws Exception {
        long limite = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < limite) {
            moteur.cycle();
            Thread.sleep(30);
        }
    }

    protected void toutEstDansLeMagasin(long avantProductions, long avantRuns) {
        org.assertj.core.api.Assertions.assertThat(productions.count()).isEqualTo(avantProductions);
        org.assertj.core.api.Assertions.assertThat(runs.count()).isEqualTo(avantRuns);
    }
}
