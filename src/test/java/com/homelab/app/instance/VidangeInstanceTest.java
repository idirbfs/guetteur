package com.homelab.app.instance;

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
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Vidange de l'instance du serveur et orphelins d'une instance arrêtée (spec arrêt propre §2). */
@SpringBootTest
class VidangeInstanceTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired VidangeInstance vidange;
    @Autowired InstancesServeur instances;
    @Autowired LeaseService lease;
    @Autowired SchedulerProperties proprietes;
    @Autowired RunStateService runState;
    @Autowired RunScheduler runScheduler;
    @Autowired RunRepository runs;
    @Autowired JobRepository jobs;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chains;
    @Autowired ChainStepRepository steps;
    @Autowired ProductionRepository productions;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.homelab.app.web.InstanceController controleur;

    private int maxAvant;

    @BeforeEach
    void isoler() {
        maxAvant = proprietes.getVidange().getMaxSecondes();
        // runs laissés RUNNING par d'autres tests du même contexte : hors de la vidange mesurée ici
        jdbc.update("update run set instance_id = null where instance_id = ? and status = 'RUNNING'", lease.instanceId());
    }

    @AfterEach
    void reprendre() {
        proprietes.getVidange().setMaxSecondes(maxAvant);
        instances.demanderReprise(lease.instanceId());
        vidange.battre();
        lease.sortirDeVidange();
    }

    @Test
    void unRunLanceParLeMoteurPorteLInstance() {
        Run r = lance();
        assertThat(runs.findById(r.getId()).orElseThrow().getInstanceId()).isEqualTo(lease.instanceId());
    }

    @Test
    void laVidangeManuelleAttendLaFinDesRunsPuisLInstanceEstVidee() {
        proprietes.getVidange().setMaxSecondes(30);
        Run r = lance();
        String moi = lease.instanceId();

        assertThat(instances.demanderVidange(moi)).isTrue();
        vidange.battre();

        attendre(() -> instances.etat(moi) == InstancesServeur.Etat.VIDANGE);
        assertThat(lease.enVidange()).isTrue();
        assertThat(lease.acquireEngineTick(60_000)).as("plus aucun lancement : lease refusé").isFalse();
        pause(1500);
        assertThat(instances.etat(moi)).as("un run tourne encore").isEqualTo(InstancesServeur.Etat.VIDANGE);

        jdbc.update("update run set status = 'DONE_OK', ended_at = current_timestamp where id = ?", r.getId());
        attendre(() -> instances.etat(moi) == InstancesServeur.Etat.VIDEE);

        // reprise : lease et trafic de nouveau acceptés
        assertThat(instances.demanderReprise(moi)).isTrue();
        vidange.battre();
        assertThat(lease.enVidange()).isFalse();
        assertThat(instances.etat(moi)).isEqualTo(InstancesServeur.Etat.ACTIVE);
    }

    @Test
    void auDelaDuDelaiLesRunsSontEchouesAvecUnMotif() {
        proprietes.getVidange().setMaxSecondes(1);
        Run r = lance(); // aucun processus réel : il ne se terminera jamais seul
        String moi = lease.instanceId();

        instances.demanderVidange(moi);
        vidange.battre();
        attendre(() -> instances.etat(moi) == InstancesServeur.Etat.VIDEE);

        Run lu = runs.findById(r.getId()).orElseThrow();
        assertThat(lu.getStatus()).as("échec par le chemin normal (pas de retry sur ce job)").isEqualTo(RunStatus.DONE_KO);
        assertThat(lu.getDetails()).contains("Arrêté").contains("délai de vidange");
    }

    @Test
    void unRunDUneInstanceArreteeEstEchoueAussitotEtCeluiDUneInstanceVivanteEstGardeTantQuIlEstRecent() {
        String morte = "morte-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Timestamp vieux = Timestamp.from(Instant.now().minus(1, ChronoUnit.MINUTES));
        jdbc.update("insert into instance_serveur (id, pod, demarree_le, battement_le, etat) values (?, ?, ?, ?, ?)",
                morte, "pod-mort", vieux, vieux, "ACTIVE");
        Run orphelin = lance();
        jdbc.update("update run set instance_id = ? where id = ?", morte, orphelin.getId());
        Run recent = lance(); // instance vivante (celle-ci), démarré à l'instant : il s'exécute
        Run fantome = lance();
        // instance vivante, mais plus aucune fin depuis 2 jours (sans timeout : seuil 65 min) : exécution perdue dans la JVM
        jdbc.update("update run set started_at = ? where id = ?",
                Timestamp.from(Instant.now().minus(2, ChronoUnit.DAYS)), fantome.getId());

        runScheduler.reconcileOrphans();

        Run lu = runs.findById(orphelin.getId()).orElseThrow();
        assertThat(lu.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(lu.getDetails()).contains(morte).contains("arrêtée");
        assertThat(runs.findById(recent.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.RUNNING);
        Run perdu = runs.findById(fantome.getId()).orElseThrow();
        assertThat(perdu.getStatus()).as("run fantôme d'une instance vivante : plus jamais bloqué").isEqualTo(RunStatus.DONE_KO);
        assertThat(perdu.getDetails()).contains("perdue");
        jdbc.update("update run set status = 'DONE_OK' where id = ?", recent.getId());
    }

    @Test
    void unSimuleEnModeThreadDUneInstanceArreteeEstEchoueAussitotMaisPasUnSimuleEnModePoll() {
        // #143 : un SIMULE en mode thread s'exécute dans la JVM qui l'a lancé (perdu avec elle), un SIMULE en mode poll non
        String morte = "morte-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Timestamp vieux = Timestamp.from(Instant.now().minus(1, ChronoUnit.MINUTES));
        jdbc.update("insert into instance_serveur (id, pod, demarree_le, battement_le, etat) values (?, ?, ?, ?, ?)",
                morte, "pod-mort", vieux, vieux, "ACTIVE");
        Run thread = lance(JobType.SIMULE, "{\"dureeMs\":600000,\"mode\":\"thread\"}");
        Run poll = lance(JobType.SIMULE, "{\"dureeMs\":600000}");
        jdbc.update("update run set instance_id = ? where id in (?, ?)", morte, thread.getId(), poll.getId());

        runScheduler.reconcileOrphans();

        Run luThread = runs.findById(thread.getId()).orElseThrow();
        assertThat(luThread.getStatus()).as("exécution perdue avec l'instance").isEqualTo(RunStatus.DONE_KO);
        assertThat(luThread.getDetails()).contains(morte).contains("arrêtée");
        assertThat(runs.findById(poll.getId()).orElseThrow().getStatus())
                .as("état en base : le poll de la nouvelle détentrice du lease le conclura").isEqualTo(RunStatus.RUNNING);
        jdbc.update("update run set status = 'DONE_OK' where id = ?", poll.getId());
        jdbc.update("delete from instance_serveur where id = ?", morte);
    }

    @Test
    void lApiListeLInstanceEtNeVideQuUneInstanceActive() {
        String moi = lease.instanceId();
        // une autre instance vivante et active prend le relais : la vidange manuelle est permise
        String autre = "autre-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Timestamp frais = Timestamp.from(Instant.now());
        jdbc.update("insert into instance_serveur (id, pod, demarree_le, battement_le, etat) values (?, ?, ?, ?, ?)",
                autre, "pod-autre", frais, frais, "ACTIVE");
        String arretee = "arretee-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        jdbc.update("insert into instance_serveur (id, pod, demarree_le, battement_le, etat) values (?, ?, ?, ?, ?)",
                arretee, "pod-arrete", frais, frais, "ARRETEE");

        assertThat(controleur.lister()).anySatisfy(v -> {
            assertThat(v.id()).isEqualTo(moi);
            assertThat(v.vivante()).isTrue();
            assertThat(v.etat()).isEqualTo(InstancesServeur.Etat.ACTIVE);
        });
        assertThat(controleur.vidanger(moi, "op").etat()).isEqualTo(InstancesServeur.Etat.VIDANGE_DEMANDEE);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controleur.vidanger(arretee, "op"))
                .isInstanceOf(com.homelab.app.web.ConflictException.class);
        assertThat(controleur.reprendre(moi, "op").etat()).isEqualTo(InstancesServeur.Etat.ACTIVE);
        jdbc.update("delete from instance_serveur where id in (?, ?)", autre, arretee);
    }

    // ------------------------------------------------------------------ fixtures

    /** Run SHELL passé RUNNING par le CAS du moteur (sans exécution réelle). */
    private Run lance() {
        return lance(JobType.SHELL, "true");
    }

    /** Run du type donné passé RUNNING par le CAS du moteur (sans exécution réelle). */
    private Run lance(JobType type, String payload) {
        String code = "VIDI" + SEQ.incrementAndGet() + "_" + System.nanoTime();
        Environment app = new Environment();
        app.setCode(code);
        app = environmentRepository.save(app);
        Chain chain = new Chain();
        chain.setEnvironment(app);
        chain.setName("chaine-" + code);
        chain = chains.save(chain);
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName("job-" + code);
        job.setType(type);
        job.setTaskPayload(payload);
        job = jobs.save(job);
        ChainStep s = new ChainStep();
        s.setChain(chain);
        s.setJob(job);
        s.setName("S");
        s = steps.save(s);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.of(2039, 1, 1).plusDays(SEQ.incrementAndGet()));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productions.save(prod);
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(job);
        r.setChainStep(s);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r = runs.saveAndFlush(r);
        assertThat(runState.markRunning(r)).isTrue();
        return r;
    }

    private static void attendre(BooleanSupplier condition) {
        long fin = System.currentTimeMillis() + 15_000;
        while (!condition.getAsBoolean()) {
            assertThat(System.currentTimeMillis()).as("condition attendue dans les 15 s").isLessThan(fin);
            pause(100);
        }
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
