package com.homelab.app;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.TriggerScheduler;
import com.homelab.app.scheduler.run.RunScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Moteur : barrière, conditions, SKIPPED et création automatique des productions liées entre applications. */
@SpringBootTest
class LiensApplicationsMoteurTest {

    private static final AtomicInteger N = new AtomicInteger();

    @Autowired RunScheduler runScheduler;
    @Autowired TriggerScheduler triggerScheduler;
    @Autowired OperatorService operatorService;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ChainLinkRepository linkRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired com.homelab.app.repository.AuditLogRepository auditLogRepository;

    private Environment app;
    private Job job;

    private Chain chaine(String nom) {
        if (app == null) {
            app = new Environment();
            app.setCode("LIENS-" + N.incrementAndGet());
            app = environmentRepository.save(app);
            job = new Job();
            job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
            job.setName("job-" + app.getCode());
            job.setType(JobType.SHELL);
            job.setTaskPayload("true");
            job = jobRepository.save(job);
        }
        Chain c = new Chain();
        c.setEnvironment(app);
        c.setName(nom + "-" + N.incrementAndGet());
        c = chainRepository.save(c);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(job);
        s.setName("etape");
        stepRepository.save(s);
        return c;
    }

    private void lier(Chain a, Chain b, DependencyCondition cond) {
        linkRepository.save(new ChainLink(a.getId(), b.getId(), cond));
    }

    private JobTrigger declencheur(Chain c, ScheduleType type, boolean actif) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(type);
        if (type == ScheduleType.CRON) {
            t.setCronExpression("0 0 3 * * *");
        }
        t.setEnabled(actif);
        return triggerRepository.save(t);
    }

    /** Production de A pour la date du jour, via le déclencheur (chemin réel de création). */
    private Production produire(Chain a) {
        return triggerScheduler.fireNow(declencheur(a, ScheduleType.MANUAL, true), Instant.now());
    }

    private Production prod(Chain c, LocalDate date) {
        return productionRepository.findByChainIdAndDateProduction(c.getId(), date).orElse(null);
    }

    private ProductionStatus statut(Production p) {
        return productionRepository.findById(p.getId()).orElseThrow().getStatus();
    }

    private void terminer(Production p, ProductionStatus s) {
        Production f = productionRepository.findById(p.getId()).orElseThrow();
        f.setStatus(s);
        f.setEndedAt(Instant.now());
        productionRepository.save(f);
    }

    @Test
    void creationAutomatiqueSansDeclencheurPropre_memeDate_idempotente() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, DependencyCondition.ON_SUCCESS);
        Production pa = produire(a);
        Production pb = prod(b, pa.getDateProduction());
        assertThat(pb).as("B sans déclencheur : production créée avec celle de A").isNotNull();
        assertThat(pb.getStatus()).isEqualTo(ProductionStatus.PENDING);
        assertThat(runRepository.findByProductionId(pb.getId())).hasSize(1);
        // idempotent : un second lancement de A ne duplique rien
        triggerScheduler.fireNow(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, a.getId()).get(0), Instant.now());
        assertThat(productionRepository.findByChainIdOrderByDateProductionDesc(b.getId())).hasSize(1);
    }

    @Test
    void creationEnCascade() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        Chain c = chaine("C");
        lier(a, b, DependencyCondition.ALWAYS);
        lier(b, c, DependencyCondition.ALWAYS);
        Production pa = produire(a);
        assertThat(prod(c, pa.getDateProduction())).isNotNull();
    }

    @Test
    void bAvecDeclencheurPropreNEstPasCreeeAutomatiquement() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        declencheur(b, ScheduleType.CRON, true);
        lier(a, b, DependencyCondition.ON_SUCCESS);
        Production pa = produire(a);
        assertThat(prod(b, pa.getDateProduction())).isNull();
    }

    @Test
    void declencheurInactifOuManuelNeCompteraPas() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        declencheur(b, ScheduleType.CRON, false);
        declencheur(b, ScheduleType.MANUAL, true);
        lier(a, b, DependencyCondition.ON_SUCCESS);
        Production pa = produire(a);
        assertThat(prod(b, pa.getDateProduction())).isNotNull();
    }

    @Test
    void barriereBAttendA() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, DependencyCondition.ON_SUCCESS);
        Production pa = produire(a);
        Production pb = prod(b, pa.getDateProduction());
        // A n'a pas encore bougé (PENDING) : pour isoler B on la laisse PENDING, mais on évite qu'elle soit traitée
        terminer(pa, ProductionStatus.RUNNING);
        runScheduler.advance();
        assertThat(statut(pb)).as("A tourne encore : B reste PENDING").isEqualTo(ProductionStatus.PENDING);
        assertThat(runRepository.findByProductionId(pb.getId())).allMatch(r -> r.getStatus() == RunStatus.WAITING);
    }

    @Test
    void conditionSuccesSatisfaite_BDemarre() {
        Production pb = scenario(DependencyCondition.ON_SUCCESS, ProductionStatus.DONE_OK);
        assertThat(statut(pb)).isIn(ProductionStatus.RUNNING, ProductionStatus.DONE_OK);
    }

    @Test
    void conditionSuccesNonSatisfaite_BSkipped() {
        Production pb = scenario(DependencyCondition.ON_SUCCESS, ProductionStatus.DONE_KO);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
        assertThat(productionRepository.findById(pb.getId()).orElseThrow().getEndedAt()).isNotNull();
        assertThat(runRepository.findByProductionId(pb.getId())).allMatch(r -> r.getStatus() == RunStatus.SKIPPED);
        assertThat(auditLogRepository.findAll()).as("événement du moteur au journal d'exploitation (#266)")
                .anyMatch(l -> "SAUT_PAR_BARRIERE".equals(l.getAction()) && pb.getId().equals(l.getProductionId()) && l.isSysteme());
    }

    @Test
    void conditionEchecSatisfaite_BDemarre() {
        Production pb = scenario(DependencyCondition.ON_FAILURE, ProductionStatus.DONE_KO);
        assertThat(statut(pb)).isIn(ProductionStatus.RUNNING, ProductionStatus.DONE_OK);
    }

    @Test
    void conditionEchecNonSatisfaite_BSkipped() {
        Production pb = scenario(DependencyCondition.ON_FAILURE, ProductionStatus.DONE_OK);
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
    }

    @Test
    void conditionToujours_BDemarreApresEchec() {
        Production pb = scenario(DependencyCondition.ALWAYS, ProductionStatus.DONE_KO);
        assertThat(statut(pb)).isIn(ProductionStatus.RUNNING, ProductionStatus.DONE_OK);
    }

    @Test
    void skippedNEstPasUnEchec_pasDeCascadeEchec() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        Chain c = chaine("C");
        lier(a, b, DependencyCondition.ON_SUCCESS);
        lier(b, c, DependencyCondition.ON_SUCCESS);
        Production pa = produire(a);
        terminer(pa, ProductionStatus.DONE_KO);
        runScheduler.advance();
        Production pb = prod(b, pa.getDateProduction());
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
        runScheduler.advance();
        // C : B SKIPPED ne satisfait pas ON_SUCCESS -> SKIPPED à son tour
        assertThat(statut(prod(c, pa.getDateProduction()))).isEqualTo(ProductionStatus.SKIPPED);
    }

    @Test
    void predecesseurSansProductionPourUneDatePassee_BSkipped() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, DependencyCondition.ALWAYS);
        LocalDate hier = LocalDate.now().minusDays(3);
        Production pb = nouvelleProduction(b, hier);
        runScheduler.advance();
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
    }

    @Test
    void predecesseurSansProductionPourUneDateEnCours_BAttend() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, DependencyCondition.ALWAYS);
        Production pb = nouvelleProduction(b, LocalDate.now().plusDays(1));
        runScheduler.advance();
        assertThat(statut(pb)).isEqualTo(ProductionStatus.PENDING);
    }

    @Test
    void autreDateNeSatisfaitPas() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, DependencyCondition.ON_SUCCESS);
        LocalDate d = LocalDate.now().plusDays(2);
        Production pa = nouvelleProduction(a, d.minusDays(1));
        terminer(pa, ProductionStatus.DONE_OK);
        Production pb = nouvelleProduction(b, d);
        runScheduler.advance();
        assertThat(statut(pb)).as("A est OK pour d-1 seulement : B (d) attend").isEqualTo(ProductionStatus.PENDING);
    }

    @Test
    void repriseDeAneRelancePasB() {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, DependencyCondition.ON_SUCCESS);
        Production pa = produire(a);
        terminer(pa, ProductionStatus.DONE_KO);
        Run ra = runRepository.findByProductionId(pa.getId()).get(0);
        ra.setStatus(RunStatus.DONE_KO);
        runRepository.save(ra);
        runScheduler.advance();
        Production pb = prod(b, pa.getDateProduction());
        assertThat(statut(pb)).isEqualTo(ProductionStatus.SKIPPED);
        operatorService.resumeProduction(pa.getId(), "test");
        assertThat(statut(pb)).as("B n'est pas relancée automatiquement").isEqualTo(ProductionStatus.SKIPPED);
    }

    // ---- outils ----

    private Production nouvelleProduction(Chain c, LocalDate date) {
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(date);
        p.setStatus(ProductionStatus.PENDING);
        p = productionRepository.save(p);
        for (ChainStep s : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(c.getId())) {
            Run r = new Run();
            r.setProduction(p);
            r.setChainStep(s);
            r.setJob(s.getJob());
            r.setStatus(RunStatus.WAITING);
            r.setAttempt(0);
            runRepository.save(r);
        }
        return p;
    }

    /** A → B ; A terminée au statut donné ; un avancement ; rend la production de B. */
    private Production scenario(DependencyCondition cond, ProductionStatus statutA) {
        Chain a = chaine("A");
        Chain b = chaine("B");
        lier(a, b, cond);
        Production pa = produire(a);
        terminer(pa, statutA);
        runScheduler.advance();
        return prod(b, pa.getDateProduction());
    }
}
