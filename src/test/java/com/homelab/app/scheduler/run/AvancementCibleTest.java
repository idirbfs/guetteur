package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Chain;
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
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Avancement ciblé (#148) : seules les productions signalées sont avancées, et la fin d'une production réveille dans le
 * même avancement l'application dépendante retenue par la barrière des liens.
 */
@SpringBootTest
class AvancementCibleTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired com.homelab.app.scheduler.SchedulerProperties properties;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired ChainLinkRepository linkRepository;
    @Autowired com.homelab.app.repository.ChainDependencyRepository dependencyRepository;

    private record Scene(Chain chain, Production prod, Run run) {
    }

    @Test
    void seuleLaProductionSigneeAvance() {
        Environment env = environnement();
        Scene a = productionSimulee(env, "a", ProductionStatus.RUNNING);
        Scene b = productionSimulee(env, "b", ProductionStatus.RUNNING);

        runScheduler.cibler(List.of(a.prod().getId()));
        assertThat(runScheduler.avancerCiblees()).isPositive();
        // la fin SIMULE arrive par son minuteur (en production, ReveilMoteur re-signale la production)
        avancerJusqua(a.prod(), () -> statut(a.run()) == RunStatus.DONE_OK);

        assertThat(statut(a.run())).isEqualTo(RunStatus.DONE_OK);
        assertThat(statut(b.run())).as("non signalée : pas avancée").isEqualTo(RunStatus.WAITING);
        assertThat(runScheduler.avancerCiblees()).as("plus rien de signalé").isZero();
    }

    @Test
    void laFinDeLaSourceReveilleLaDependanteDansLeMemeAvancement() {
        Environment env = environnement();
        Scene source = productionSimulee(env, "source", ProductionStatus.RUNNING);
        Scene dependante = productionSimulee(env, "dependante", ProductionStatus.PENDING);
        linkRepository.save(new ChainLink(source.chain().getId(), dependante.chain().getId(), DependencyCondition.ON_SUCCESS));

        // la dépendante est d'abord retenue par la barrière (source en cours)
        runScheduler.cibler(List.of(dependante.prod().getId()));
        runScheduler.avancerCiblees();
        assertThat(statut(dependante.run())).isEqualTo(RunStatus.WAITING);

        // seule la source est signalée : sa fin réveille la dépendante, qui démarre sans être signalée elle-même
        avancerJusqua(source.prod(), () -> statut(dependante.run()) == RunStatus.DONE_OK);

        assertThat(productionRepository.findById(source.prod().getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.DONE_OK);
        assertThat(statut(dependante.run())).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void enModeReveilLeFiletPasseApresLesEvenements() {
        Environment env = environnement();
        Scene filet = productionSimulee(env, "filet", ProductionStatus.RUNNING);
        Scene evenement = productionSimulee(env, "evenement", ProductionStatus.RUNNING);
        java.util.concurrent.atomic.AtomicInteger reveils = new java.util.concurrent.atomic.AtomicInteger();
        runScheduler.surReveilCible(reveils::incrementAndGet);
        long delai = properties.getAvancementFiletDelaiMaxMs();
        properties.setAvancementFiletDelaiMaxMs(0); // sans part garantie : le filet attend que plus rien ne soit signalé
        try {
            assertThat(runScheduler.modeReveil()).isTrue();
            assertThat(runScheduler.planifierLeFilet()).as("productions du filet inscrites").isGreaterThanOrEqualTo(2);
            assertThat(reveils.get()).as("le filet réveille le moteur").isPositive();

            // un événement attend : la passe ne prend que lui, le filet attend son tour
            runScheduler.cibler(List.of(evenement.prod().getId()));
            runScheduler.avancerCiblees();
            assertThat(statut(evenement.run())).isNotEqualTo(RunStatus.WAITING);
            assertThat(statut(filet.run())).isEqualTo(RunStatus.WAITING);

            // plus d'événement : le filet avance (par parts, jusqu'à épuisement de la file)
            for (int i = 0; i < 200 && runScheduler.aDesCibles() && statut(filet.run()) == RunStatus.WAITING; i++) {
                runScheduler.avancerCiblees();
            }
            assertThat(statut(filet.run())).isNotEqualTo(RunStatus.WAITING);
        } finally {
            properties.setAvancementFiletDelaiMaxMs(delai);
            runScheduler.surReveilCible(null); // les autres tests attendent le mode synchrone
            while (runScheduler.aDesCibles()) {
                runScheduler.avancerCiblees();
            }
        }
    }

    /** Part garantie (#148) : passé le délai maximal, le filet est servi même quand une production signalée attend. */
    @Test
    void enModeReveilLeFiletEstServiAuMoinsUneFoisParDelai() throws InterruptedException {
        Environment env = environnement();
        Scene filet = productionSimulee(env, "filet", ProductionStatus.RUNNING);
        Scene evenement = productionSimulee(env, "evenement", ProductionStatus.RUNNING);
        runScheduler.surReveilCible(() -> { });
        long delai = properties.getAvancementFiletDelaiMaxMs();
        properties.setAvancementFiletDelaiMaxMs(1);
        try {
            runScheduler.planifierLeFilet();
            Thread.sleep(5); // délai maximal dépassé
            runScheduler.cibler(List.of(evenement.prod().getId()));
            runScheduler.avancerCiblees();
            assertThat(statut(evenement.run())).isNotEqualTo(RunStatus.WAITING);
            assertThat(statut(filet.run())).as("servi avec l'événement : délai dépassé").isNotEqualTo(RunStatus.WAITING);
        } finally {
            properties.setAvancementFiletDelaiMaxMs(delai);
            runScheduler.surReveilCible(null);
            while (runScheduler.aDesCibles()) {
                runScheduler.avancerCiblees();
            }
        }
    }

    /**
     * Mode réveil : une production n'est relue à la passe suivante que si elle peut encore avancer (#148). Un saut propagé
     * pendant la passe (B sauté car A a échoué) doit débloquer C (« toujours » après B) dans le MÊME avancement, sans nouvel
     * événement.
     */
    @Test
    void enModeReveilUnRunConcluDansLaPasseFaitRelireSaProduction() {
        Environment env = environnement();
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("saut-" + env.getCode());
        chain = chainRepository.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.now());
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        p = productionRepository.save(p);
        ChainStep a = etape(chain, "A");
        ChainStep b = etape(chain, "B");
        ChainStep c = etape(chain, "C");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        dependance(c, b, DependencyCondition.ALWAYS);
        Run ra = run(p, a, RunStatus.DONE_KO);
        Run rb = run(p, b, RunStatus.WAITING);
        Run rc = run(p, c, RunStatus.WAITING);

        runScheduler.surReveilCible(() -> { });
        try {
            runScheduler.cibler(List.of(p.getId()));
            runScheduler.avancerCiblees();
            assertThat(statut(ra)).isEqualTo(RunStatus.DONE_KO);
            assertThat(statut(rb)).as("sauté : son prérequis a échoué").isEqualTo(RunStatus.SKIPPED);
            assertThat(statut(rc)).as("débloqué dans le même avancement par le saut de B").isNotEqualTo(RunStatus.WAITING);
        } finally {
            runScheduler.surReveilCible(null);
            while (runScheduler.aDesCibles()) {
                runScheduler.avancerCiblees();
            }
        }
    }

    /**
     * Mode réveil : un run conclu par le poll pendant la passe (fin SIMULE échue, sans minuteur) doit lancer son successeur dans
     * le MÊME avancement : sa fin est écrite en fin de passe (lot), sans réveil (transition de l'avancement lui-même).
     */
    @Test
    void enModeReveilUneFinConclueParLePollLanceLeSuccesseur() {
        Environment env = environnement();
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("poll-" + env.getCode());
        chain = chainRepository.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.now());
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        p = productionRepository.save(p);
        ChainStep a = etape(chain, "A");
        ChainStep b = etape(chain, "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        Run ra = new Run();
        ra.setProduction(p);
        ra.setJob(a.getJob());
        ra.setChainStep(a);
        ra.setStatus(RunStatus.RUNNING);
        ra.setAttempt(1);
        ra.setScheduledAt(Instant.now().minusSeconds(2));
        ra.setStartedAt(Instant.now().minusSeconds(1)); // durée 0 échue, aucun minuteur : seul le poll la conclut
        ra = runRepository.save(ra);
        Run rb = run(p, b, RunStatus.WAITING);

        runScheduler.surReveilCible(() -> { });
        try {
            runScheduler.cibler(List.of(p.getId()));
            runScheduler.avancerCiblees();
            assertThat(statut(ra)).isEqualTo(RunStatus.DONE_OK);
            assertThat(statut(rb)).as("lancé dans le même avancement que la fin de A").isNotEqualTo(RunStatus.WAITING);
        } finally {
            runScheduler.surReveilCible(null);
            while (runScheduler.aDesCibles()) {
                runScheduler.avancerCiblees();
            }
        }
    }

    private ChainStep etape(Chain chain, String nom) {
        Job j = new Job();
        j.setChainId(chain.getId());
        j.setName("sim-" + SEQ.incrementAndGet());
        j.setType(JobType.SIMULE);
        j.setTaskPayload("{\"dureeMs\":0}");
        j = jobRepository.save(j);
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(j);
        s.setName(nom);
        return stepRepository.save(s);
    }

    private void dependance(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
        com.homelab.app.domain.ChainDependency d = new com.homelab.app.domain.ChainDependency();
        d.setStep(step);
        d.setDependsOnStep(prerequis);
        d.setCondition(condition);
        dependencyRepository.save(d);
    }

    private Run run(Production p, ChainStep s, RunStatus statut) {
        Run r = new Run();
        r.setProduction(p);
        r.setJob(s.getJob());
        r.setChainStep(s);
        r.setStatus(statut);
        r.setAttempt(statut == RunStatus.WAITING ? 0 : 1);
        r.setScheduledAt(Instant.now());
        if (statut != RunStatus.WAITING) {
            r.setStartedAt(Instant.now());
            r.setEndedAt(Instant.now());
        }
        return runRepository.save(r);
    }

    /** Signale la production et avance jusqu'à la condition (au plus 5 s) : seule {@code p} est signalée. */
    private void avancerJusqua(Production p, java.util.function.BooleanSupplier condition) {
        long fin = System.currentTimeMillis() + 5000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < fin) {
            runScheduler.cibler(List.of(p.getId()));
            runScheduler.avancerCiblees();
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Environment environnement() {
        Environment env = new Environment();
        env.setCode("CIBLE" + SEQ.incrementAndGet() + "-" + System.nanoTime());
        return environmentRepository.save(env);
    }

    /** Production d'une étape SIMULE immédiate (durée 0), run WAITING. */
    private Scene productionSimulee(Environment env, String nom, ProductionStatus statut) {
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName(nom + "-" + env.getCode());
        chain = chainRepository.save(chain);
        Job j = new Job();
        j.setChainId(chain.getId());
        j.setName("sim-" + SEQ.incrementAndGet());
        j.setType(JobType.SIMULE);
        j.setTaskPayload("{\"dureeMs\":0}");
        j = jobRepository.save(j);
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(j);
        s.setName("E");
        s = stepRepository.save(s);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.now());
        p.setStatus(statut);
        if (statut == ProductionStatus.RUNNING) {
            p.setStartedAt(Instant.now());
        }
        p = productionRepository.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setJob(j);
        r.setChainStep(s);
        r.setStatus(RunStatus.WAITING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        r = runRepository.save(r);
        return new Scene(chain, p, r);
    }

    private RunStatus statut(Run r) {
        return runRepository.findById(r.getId()).orElseThrow().getStatus();
    }
}
