package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Plan de la journée, historique et impact VERSION_RECENTE de l'écran Exploitation (#267), mode postgres. */
@SpringBootTest
@AutoConfigureMockMvc
class PlanHistoriqueTest {

    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired JobTriggerRepository declencheurs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired ChainVersionRepository versions;
    @Autowired ClockService clock;

    private Environment env(String code) {
        Environment e = new Environment();
        e.setCode(code);
        return environments.save(e);
    }

    private Chain chaine(Environment e, String nom) {
        Chain c = new Chain();
        c.setEnvironment(e);
        c.setName(nom);
        return chaines.save(c);
    }

    private ChainStep etape(Chain c, String nom) {
        Job j = new Job();
        j.setChainId(c.getId());
        j.setName(nom);
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j = jobs.save(j);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(j);
        s.setName(nom);
        return etapes.save(s);
    }

    private void apres(ChainStep e, ChainStep prerequis) {
        ChainDependency d = new ChainDependency();
        d.setStep(e);
        d.setDependsOnStep(prerequis);
        d.setCondition(DependencyCondition.ON_SUCCESS);
        dependances.save(d);
    }

    private Production production(Chain c, LocalDate date, int occurrence, ProductionStatus statut) {
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(date);
        p.setOccurrence(occurrence);
        p.setStatus(statut);
        p.setStartedAt(date.atStartOfDay(clock.zone()).plusHours(6).plusMinutes(occurrence * 30L).toInstant());
        if (statut != ProductionStatus.RUNNING && statut != ProductionStatus.PENDING) {
            p.setEndedAt(p.getStartedAt().plusSeconds(60));
        }
        return productions.save(p);
    }

    /** Trois exécutions OK de {@code secondes} : la durée prévue du job vaut {@code secondes}. */
    private void historiqueDe(ChainStep e, long secondes, int ilYA) {
        for (int i = 0; i < 3; i++) {
            Production p = production(e.getChain(), LocalDate.now().minusDays(ilYA + i), 0, ProductionStatus.DONE_OK);
            Run r = new Run();
            r.setProduction(p);
            r.setChainStep(e);
            r.setJob(e.getJob());
            r.setStatus(RunStatus.DONE_OK);
            r.setAttempt(1);
            r.setStartedAt(p.getStartedAt());
            r.setEndedAt(p.getStartedAt().plusSeconds(secondes));
            runs.save(r);
        }
    }

    private JobTrigger declencheur(Chain c, ScheduleType type, String cron, Integer cycle) {
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(c.getId());
        t.setScheduleType(type);
        t.setCronExpression(cron);
        t.setCycleSeconds(cycle);
        t.setEnabled(true);
        if (type == ScheduleType.CYCLIC) {
            t.setWindowStartTime(LocalTime.of(8, 0));
            t.setWindowEndTime(LocalTime.of(10, 0));
        }
        return declencheurs.save(t);
    }

    @Test
    void planDeLaJournee() throws Exception {
        Environment e = env("PLAN");
        Chain quotidienne = chaine(e, "FACTURATION");
        ChainStep a = etape(quotidienne, "EXTRAIRE");
        ChainStep b = etape(quotidienne, "ENVOYER");
        apres(b, a);
        historiqueDe(a, 600, 20);
        historiqueDe(b, 300, 30);
        declencheur(quotidienne, ScheduleType.CRON, "0 0 6 * * *", null);
        Chain cyclique = chaine(e, "SYNCHRO");
        etape(cyclique, "SYNC");
        declencheur(cyclique, ScheduleType.CYCLIC, null, 1800);
        LocalDate demain = clock.today().plusDays(1);
        production(cyclique, demain, 0, ProductionStatus.DONE_OK);
        production(cyclique, demain, 1, ProductionStatus.RUNNING);
        Instant six = ZonedDateTime.of(demain, LocalTime.of(6, 0), clock.zone()).toInstant();

        mvc.perform(get("/api/v1/exploitation/plan").param("date", demain.toString())
                        .param("environmentId", e.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dateProduction").value(demain.toString()))
                .andExpect(jsonPath("$.fenetre.debut").value(demain.atStartOfDay(clock.zone()).toInstant().toString()))
                .andExpect(jsonPath("$.voies", hasSize(2)))
                .andExpect(jsonPath("$.voies[?(@.application=='FACTURATION')].statut").value("WAITING"))
                .andExpect(jsonPath("$.voies[?(@.application=='FACTURATION')].prevu.debut").value(six.toString()))
                // chemin le plus long : 600 s puis 300 s
                .andExpect(jsonPath("$.voies[?(@.application=='FACTURATION')].prevu.fin").value(six.plusSeconds(900).toString()))
                .andExpect(jsonPath("$.voies[?(@.application=='FACTURATION')].cycle").value(org.hamcrest.Matchers.contains((Object) null)))
                .andExpect(jsonPath("$.voies[?(@.application=='SYNCHRO')].statut").value("RUNNING"))
                .andExpect(jsonPath("$.voies[?(@.application=='SYNCHRO')].cycle.periodeMs").value(1800000))
                .andExpect(jsonPath("$.voies[?(@.application=='SYNCHRO')].cycle.occurrences[*].statut")
                        .value(org.hamcrest.Matchers.contains("DONE_OK", "RUNNING")))
                .andExpect(jsonPath("$.voies[?(@.application=='SYNCHRO')].reel.fin").value(org.hamcrest.Matchers.contains((Object) null)));
    }

    @Test
    void historiqueParJour() throws Exception {
        Environment e = env("HISTO");
        Chain c = chaine(e, "PAIE");
        ChainStep s = etape(c, "CALCUL");
        LocalDate j3 = clock.today().minusDays(3);
        LocalDate j2 = clock.today().minusDays(2);
        production(c, j3, 0, ProductionStatus.DONE_OK);
        production(c, j3, 1, ProductionStatus.DONE_OK);
        Production ko = production(c, j2, 0, ProductionStatus.DONE_KO);
        Run r = new Run();
        r.setProduction(ko);
        r.setChainStep(s);
        r.setJob(s.getJob());
        r.setStatus(RunStatus.DONE_KO);
        r.setAttempt(1);
        runs.save(r);
        versions.save(new ChainVersion(c.getId(), 4L, "{}", "alice", "passage en SFTP", "PUBLISHED",
                j3.atStartOfDay(clock.zone()).plusHours(10).toInstant()));

        mvc.perform(get("/api/v1/exploitation/historique").param("du", j3.minusDays(1).toString()).param("au", j2.toString())
                        .param("chainId", c.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[0].etat").value("AUCUNE"))
                .andExpect(jsonPath("$[0].total").value(0))
                .andExpect(jsonPath("$[1].etat").value("OK"))
                .andExpect(jsonPath("$[1].ok").value(2))
                .andExpect(jsonPath("$[1].nonBasculee").value(false))
                .andExpect(jsonPath("$[1].changementVersion.application").value("PAIE"))
                .andExpect(jsonPath("$[1].changementVersion.version").value("V4"))
                .andExpect(jsonPath("$[2].etat").value("KO"))
                .andExpect(jsonPath("$[2].ko").value(1))
                .andExpect(jsonPath("$[2].nonBasculee").value(true));

        mvc.perform(get("/api/v1/exploitation/historique").param("du", j3.toString()).param("au", j2.toString())
                        .param("jobId", s.getJob().getId().toString()))
                .andExpect(jsonPath("$[0].total").value(0))
                .andExpect(jsonPath("$[1].ko").value(1));

        mvc.perform(get("/api/v1/exploitation/historique").param("du", j3.minusDays(92).toString()).param("au", j3.toString()))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALIDE"));
    }

    @Test
    void versionRecenteSurUnIncident() throws Exception {
        Environment e = env("VREC");
        Chain c = chaine(e, "EXPORT");
        ChainStep s = etape(c, "EXPORT_COMPTA");
        Production p = production(c, clock.today(), 0, ProductionStatus.DONE_KO);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(s.getJob());
        r.setStatus(RunStatus.DONE_KO);
        r.setAttempt(1);
        r.setEndedAt(Instant.now());
        runs.save(r);
        Instant publiee = Instant.now().minusSeconds(3 * 86400);
        versions.save(new ChainVersion(c.getId(), 3L, "{}", "alice", "passage en SFTP", "PUBLISHED", publiee));
        versions.save(new ChainVersion(c.getId(), 2L, "{}", "alice", "ancienne", "PUBLISHED", Instant.now().minusSeconds(30 * 86400)));

        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", c.getId().toString()))
                .andExpect(jsonPath("$.incidents[0].impacts[?(@.type=='VERSION_RECENTE')].version.version").value("V3"))
                .andExpect(jsonPath("$.incidents[0].impacts[?(@.type=='VERSION_RECENTE')].version.resume").value("passage en SFTP"));
    }
}
