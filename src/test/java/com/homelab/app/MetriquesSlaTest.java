package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ExpectedDurationService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.run.RunStateService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Métriques de SLA : valeurs, tags, seuil de dépassement, mesure unique, étapes en aval, noms exposés. */
@SpringBootTest
class MetriquesSlaTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired MeterRegistry registry;
    @Autowired RunStateService runState;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired ExpectedDurationService expectedDuration;

    private record Contexte(Application app, Chain chain, Production production, Job job) {
    }

    private Contexte contexte(Long parentRunId) {
        String code = "SLA-" + SEQ.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        job = jobRepository.save(job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.of(2026, 1, 1));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setParentRunId(parentRunId); // écrit une seule fois, à la création
        prod = productionRepository.save(prod);
        return new Contexte(app, chain, prod, job);
    }

    private ChainStep etape(Contexte c, String nom) {
        ChainStep s = new ChainStep();
        s.setChain(c.chain());
        s.setJob(c.job());
        s.setName(nom);
        return stepRepository.save(s);
    }

    private Run run(Contexte c, ChainStep step, Instant slot, RunStatus statut) {
        Run r = new Run();
        r.setProduction(c.production());
        r.setChainStep(step);
        r.setJob(c.job());
        r.setScheduledAt(slot);
        r.setStatus(statut);
        r.setAttempt(0);
        return runRepository.save(r);
    }

    private Timer retard(Contexte c, String origine, String position) {
        return registry.find("scheduler_run_retard_demarrage")
                .tags("application", c.app().getCode(), "chaine", c.chain().getName(), "type", "SHELL",
                        "origine", origine, "position", position)
                .timer();
    }

    private double compteur(String nom, Contexte c, String origine) {
        var ct = registry.find(nom).tags("application", c.app().getCode(), "chaine", c.chain().getName(),
                "origine", origine).counter();
        return ct == null ? 0 : ct.count();
    }

    @Test
    void retardDeDemarrageDUnRunDeTete() {
        Contexte c = contexte(null);
        ChainStep step = etape(c, "a");
        // créneau il y a 500 ms : le démarrage réel (horloge du service) tombe peu après ; on fixe l'écart exact
        Run r = run(c, step, Instant.now().minusMillis(500), RunStatus.PENDING);
        assertThat(runState.markRunning(r)).isTrue();
        Timer t = retard(c, "planifie", "tete");
        assertThat(t).isNotNull();
        assertThat(t.count()).isEqualTo(1);
        // >= 0,5 s (écart créneau -> démarrage), borne haute large pour la lenteur de la machine de test
        assertThat(t.totalTime(TimeUnit.MILLISECONDS)).isBetween(500.0, 20_000.0);
        assertThat(compteur("scheduler_sla_demarrages_total", c, "planifie")).isEqualTo(1);
    }

    @Test
    void enregistrementExactEtSeuilDeDepassement() {
        Contexte c = contexte(null);
        var sla = new MetriquesSla(registry, runRepository, dependencyRepository, expectedDuration, 1000, 3_600_000);
        sla.enregistrerDemarrage(c.app().getCode(), c.chain().getName(), "SHELL", "planifie", "tete", 500);
        sla.enregistrerDemarrage(c.app().getCode(), c.chain().getName(), "SHELL", "planifie", "tete", 1000);
        sla.enregistrerDemarrage(c.app().getCode(), c.chain().getName(), "SHELL", "planifie", "tete", 1001);
        sla.enregistrerDemarrage(c.app().getCode(), c.chain().getName(), "SHELL", "planifie", "tete", 30_000);
        Timer t = retard(c, "planifie", "tete");
        assertThat(t.count()).isEqualTo(4);
        assertThat(t.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(32_501.0);
        assertThat(compteur("scheduler_sla_demarrages_total", c, "planifie")).isEqualTo(4);
        // seuil strict : 500 et 1000 ne dépassent pas, 1001 et 30000 oui
        assertThat(compteur("scheduler_sla_depasse_total", c, "planifie")).isEqualTo(2);
    }

    @Test
    void pasDeDoubleEnregistrementNiRetry() {
        Contexte c = contexte(null);
        ChainStep step = etape(c, "a");
        Run r = run(c, step, Instant.now(), RunStatus.PENDING);
        assertThat(runState.markRunning(r)).isTrue();
        // CAS perdu : le run est déjà RUNNING, aucune nouvelle mesure
        assertThat(runState.markRunning(r)).isFalse();
        assertThat(retard(c, "planifie", "tete").count()).isEqualTo(1);
        // retry : seconde tentative (attempt = 2) exclue
        Run fresh = runRepository.findById(r.getId()).orElseThrow();
        fresh.setStatus(RunStatus.PENDING);
        runRepository.saveAndFlush(fresh);
        assertThat(runState.markRunning(fresh)).isTrue();
        assertThat(runRepository.findById(r.getId()).orElseThrow().getAttempt()).isEqualTo(2);
        assertThat(retard(c, "planifie", "tete").count()).isEqualTo(1);
        assertThat(compteur("scheduler_sla_demarrages_total", c, "planifie")).isEqualTo(1);
    }

    @Test
    void etapeEnAvalMesureeDepuisLaFinDuPredecesseur() {
        Contexte c = contexte(null);
        ChainStep a = etape(c, "a");
        ChainStep b = etape(c, "b");
        ChainDependency dep = new ChainDependency();
        dep.setStep(b);
        dep.setDependsOnStep(a);
        dependencyRepository.save(dep);
        Instant slot = Instant.now().minusSeconds(3600);
        Run ra = run(c, a, slot, RunStatus.DONE_OK);
        ra.setStartedAt(slot);
        ra.setEndedAt(Instant.now().minusMillis(300)); // a a duré presque 1 h : ce n'est pas un retard pour b
        runRepository.saveAndFlush(ra);
        Run rb = run(c, b, slot, RunStatus.PENDING);
        assertThat(runState.markRunning(rb)).isTrue();
        Timer t = retard(c, "planifie", "aval");
        assertThat(t).isNotNull();
        assertThat(t.totalTime(TimeUnit.MILLISECONDS)).isBetween(300.0, 20_000.0);
        assertThat(retard(c, "planifie", "tete")).isNull();
    }

    @Test
    void retardAuDelaDuMaximumClasseEnReprise() {
        Contexte c = contexte(null);
        ChainStep step = etape(c, "a");
        Run r = run(c, step, Instant.now().minusSeconds(7200), RunStatus.PENDING);
        assertThat(runState.markRunning(r)).isTrue();
        assertThat(retard(c, "reprise", "tete")).isNotNull();
        assertThat(retard(c, "planifie", "tete")).isNull();
    }

    @Test
    void sousChaine() {
        Contexte parent = contexte(null);
        Run runParent = run(parent, etape(parent, "p"), Instant.now(), RunStatus.RUNNING);
        Contexte c = contexte(runParent.getId());
        Run r = run(c, etape(c, "a"), Instant.now(), RunStatus.PENDING);
        assertThat(runState.markRunning(r)).isTrue();
        assertThat(retard(c, "sous_chaine", "tete")).isNotNull();
    }

    @Test
    void dureeEtDepassementDeFin() {
        Contexte c = contexte(null);
        var sla = new MetriquesSla(registry, runRepository, dependencyRepository, expectedDuration, 1000, 3_600_000);
        sla.enregistrerFin(c.app().getCode(), c.chain().getName(), "SHELL", "DONE_OK", 12_000, 10_000L);
        sla.enregistrerFin(c.app().getCode(), c.chain().getName(), "SHELL", "DONE_KO", 4_000, 10_000L); // en avance : 0
        sla.enregistrerFin(c.app().getCode(), c.chain().getName(), "SHELL", "DONE_OK", 7_000, null);   // prévue inconnue
        Timer duree = registry.find("scheduler_run_duree").tags("application", c.app().getCode(),
                "chaine", c.chain().getName(), "type", "SHELL", "statut", "DONE_OK").timer();
        assertThat(duree.count()).isEqualTo(2);
        assertThat(duree.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(19_000.0);
        Timer dep = registry.find("scheduler_run_depassement_fin").tags("application", c.app().getCode(),
                "chaine", c.chain().getName(), "type", "SHELL").timer();
        assertThat(dep.count()).isEqualTo(2);
        assertThat(dep.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(2_000.0);
    }

    @Test
    void nomsPrometheusExposes() {
        var prom = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        var sla = new MetriquesSla(prom, runRepository, dependencyRepository, expectedDuration, 1000, 3_600_000);
        sla.enregistrerDemarrage("a", "c", "SHELL", "planifie", "tete", 2000);
        sla.enregistrerFin("a", "c", "SHELL", "DONE_OK", 5000, 1000L);
        String s = prom.scrape();
        assertThat(s).contains("scheduler_run_retard_demarrage_seconds_bucket{")
                .contains("scheduler_run_retard_demarrage_seconds_count{")
                .contains("scheduler_run_retard_demarrage_seconds_sum{")
                .contains("scheduler_sla_depasse_total{")
                .contains("scheduler_sla_demarrages_total{")
                .contains("scheduler_run_duree_seconds_bucket{")
                .contains("scheduler_run_depassement_fin_seconds_bucket{");
        // le tableau de bord lit aussi la durée de rétention (Timer déjà nommé en _seconds) : pas de suffixe doublé
        Timer.builder("scheduler_retention_duration_seconds").register(prom).record(Duration.ofSeconds(1));
        assertThat(prom.scrape()).contains("scheduler_retention_duration_seconds_count")
                .doesNotContain("seconds_seconds");
        assertThat(s).contains("le=\"0.25\"").contains("le=\"300.0\"");
    }
}
