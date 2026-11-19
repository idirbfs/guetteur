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
import com.homelab.app.scheduler.ExpectedDurationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Durée prévue d'un job : moyenne (arrondie à la seconde la plus proche, demi vers le haut) des durées
 * des 10 derniers runs DONE_OK, absente sous 3 échantillons. Durées nulles ou négatives ignorées.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ExpectedDurationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    @Autowired ExpectedDurationService service;
    @Autowired com.homelab.app.scheduler.OperatorService operatorService;
    @Autowired com.homelab.app.scheduler.run.RunStateService runState;
    @Autowired MockMvc mvc;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;

    private Job nouveauJob() {
        String code = "EXPDUR-" + SEQ.incrementAndGet();
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-" + code);
        job.setType(JobType.SHELL);
        job.setTaskPayload("true");
        return jobRepository.save(job);
    }

    private int jour = 0;

    /** Run terminé commençant à BASE+rang heures, d'une durée en millisecondes (null = pas de date). */
    private Run run(Job job, RunStatus statut, int rang, Long dureeMs, boolean avecDebut, boolean avecFin) {
        Application app = JobsDeTest.applicationDe(chainRepository, job);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + app.getCode() + "-" + (jour++));
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.of(2026, 1, 1));
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(BASE);
        prod = productionRepository.save(prod);
        Instant debut = BASE.plusSeconds(3600L * rang);
        Run r = new Run();
        r.setProduction(prod);
        r.setJob(job);
        r.setStatus(statut);
        r.setAttempt(1);
        if (avecDebut) {
            r.setStartedAt(debut);
        }
        if (avecFin) {
            r.setEndedAt(debut.plusMillis(dureeMs));
        }
        return runRepository.save(r);
    }

    private Run ok(Job job, int rang, long secondes) {
        return run(job, RunStatus.DONE_OK, rang, secondes * 1000, true, true);
    }

    @Test
    void moyenneDesDixDernieres() {
        Job job = nouveauJob();
        // 2 runs anciens très longs (1000 s) puis 10 récents de 10, 20, ..., 100 s : moyenne 55
        ok(job, 0, 1000);
        ok(job, 1, 1000);
        for (int i = 1; i <= 10; i++) {
            ok(job, 1 + i, 10L * i);
        }
        assertThat(service.expectedSeconds(job.getId())).contains(55L);
    }

    @Test
    void arrondiALaSecondeLaPlusProche() {
        Job job = nouveauJob();
        run(job, RunStatus.DONE_OK, 0, 10_000L, true, true);
        run(job, RunStatus.DONE_OK, 1, 10_000L, true, true);
        run(job, RunStatus.DONE_OK, 2, 11_000L, true, true);
        // moyenne 10,333 s -> 10
        assertThat(service.expectedSeconds(job.getId())).contains(10L);
        run(job, RunStatus.DONE_OK, 3, 11_000L, true, true);
        // moyenne 10,5 s -> 11 (demi vers le haut)
        assertThat(service.expectedSeconds(job.getId())).contains(11L);
    }

    @Test
    void videSousTroisEchantillons() {
        Job job = nouveauJob();
        ok(job, 0, 10);
        ok(job, 1, 20);
        assertThat(service.expectedSeconds(job.getId())).isEmpty();
        ok(job, 2, 30);
        assertThat(service.expectedSeconds(job.getId())).contains(20L);
    }

    @Test
    void ignoreLesRunsEnEchec() {
        Job job = nouveauJob();
        ok(job, 0, 10);
        ok(job, 1, 20);
        run(job, RunStatus.DONE_KO, 2, 500_000L, true, true);
        run(job, RunStatus.ABORTED, 3, 500_000L, true, true);
        run(job, RunStatus.SKIPPED, 4, 500_000L, true, true);
        assertThat(service.expectedSeconds(job.getId())).as("2 DONE_OK seulement").isEmpty();
        ok(job, 5, 30);
        assertThat(service.expectedSeconds(job.getId())).contains(20L);
    }

    @Test
    void ignoreLesAutresJobs() {
        Job job = nouveauJob();
        Job autre = nouveauJob();
        ok(job, 0, 10);
        ok(job, 1, 20);
        for (int i = 0; i < 5; i++) {
            ok(autre, i, 900);
        }
        assertThat(service.expectedSeconds(job.getId())).isEmpty();
        ok(job, 2, 30);
        assertThat(service.expectedSeconds(job.getId())).contains(20L);
    }

    @Test
    void ignoreLesRunsSansDates() {
        Job job = nouveauJob();
        ok(job, 0, 10);
        ok(job, 1, 20);
        run(job, RunStatus.DONE_OK, 2, 0L, false, true);   // sans début
        run(job, RunStatus.DONE_OK, 3, 0L, true, false);   // sans fin
        assertThat(service.expectedSeconds(job.getId())).isEmpty();
        ok(job, 4, 30);
        assertThat(service.expectedSeconds(job.getId())).contains(20L);
    }

    @Test
    void ignoreLesDureesNullesOuNegatives() {
        Job job = nouveauJob();
        ok(job, 0, 10);
        ok(job, 1, 20);
        run(job, RunStatus.DONE_OK, 2, 0L, true, true);        // durée nulle
        run(job, RunStatus.DONE_OK, 3, -5_000L, true, true);   // horloge reculée
        assertThat(service.expectedSeconds(job.getId())).isEmpty();
        ok(job, 4, 30);
        assertThat(service.expectedSeconds(job.getId())).contains(20L);
    }

    @Test
    void dureeDUnRunReussiEnDeuxiemeTentativeSansLeDelaiDeRelance() throws Exception {
        // 1re tentative commencée il y a 10 min (puis échec et délai de relance) ; la 2e réussit en
        // une fraction de seconde : la durée retenue est celle de la 2e tentative seulement
        Job job = nouveauJob();
        for (int i = 0; i < 3; i++) {
            Run r = run(job, RunStatus.PENDING, i, null, false, false);
            r.setStartedAt(Instant.now().minusSeconds(600));
            r = runRepository.save(r);
            assertThat(runState.markRunning(r)).isTrue();
            Thread.sleep(20);
            runState.markTerminal(r, RunStatus.DONE_OK, 0, null, null);
        }
        assertThat(service.stats(job.getId()).samples()).isEqualTo(3);
        assertThat(service.expectedSeconds(job.getId())).contains(0L);
    }

    @Test
    void ignoreLesRunsForcesOk() {
        // règle : un run forcé OK n'est pas un échantillon (sa durée est celle d'un échec, ex. un timeout)
        Job job = nouveauJob();
        for (int i = 0; i < 9; i++) {
            ok(job, i, 60);
        }
        Run tueAuTimeout = run(job, RunStatus.DONE_KO, 9, 3_600_000L, true, true);
        operatorService.forceOk(tueAuTimeout.getId(), "alice");
        assertThat(runRepository.findById(tueAuTimeout.getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_OK);

        ExpectedDurationService.Stats stats = service.stats(job.getId());
        assertThat(stats.expectedSeconds()).contains(60L);
        assertThat(stats.samples()).isEqualTo(9);
    }

    @Test
    void statsRenvoieMoyenneEtEchantillons() throws Exception {
        Job job = nouveauJob();
        for (int i = 0; i < 12; i++) {
            ok(job, i, 10L + i); // les 10 plus récents : 12..21 -> moyenne 16,5 -> 17
        }
        mvc.perform(get("/api/v1/jobs/" + job.getId() + "/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expectedSeconds").value(17))
                .andExpect(jsonPath("$.samples").value(10));
        mvc.perform(get("/api/jobs/" + job.getId() + "/stats")).andExpect(status().isOk());
    }

    @Test
    void statsSansDonneesSuffisantes() throws Exception {
        Job job = nouveauJob();
        ok(job, 0, 10);
        ok(job, 1, 20);
        mvc.perform(get("/api/v1/jobs/" + job.getId() + "/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expectedSeconds").doesNotExist())
                .andExpect(jsonPath("$.expectedSeconds").isEmpty())
                .andExpect(jsonPath("$.samples").value(2));
    }

    @Test
    void statsJobInconnu() throws Exception {
        mvc.perform(get("/api/v1/jobs/999999/stats")).andExpect(status().isNotFound());
    }
}
