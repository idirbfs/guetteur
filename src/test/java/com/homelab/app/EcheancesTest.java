package com.homelab.app;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Échéances des applications (#268), mode postgres. */
@SpringBootTest
@AutoConfigureMockMvc
class EcheancesTest {

    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired CalendarRepository calendriers;
    @Autowired AuditLogRepository audits;
    @Autowired ClockService clock;

    private record Jeu(Chain chaine, ChainStep etape) {
    }

    /** Application à une étape dont le job dure habituellement 600 s (trois exécutions OK passées). */
    private Jeu jeu(String code) {
        Environment e = new Environment();
        e.setCode(code);
        e = environments.save(e);
        Chain c = new Chain();
        c.setEnvironment(e);
        c.setName("APP-" + code);
        c = chaines.save(c);
        Job j = new Job();
        j.setChainId(c.getId());
        j.setName("JOB-" + code);
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j = jobs.save(j);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(j);
        s.setName("E");
        s = etapes.save(s);
        for (int i = 0; i < 3; i++) {
            Production p = production(c, clock.today().minusDays(10 + i), ProductionStatus.DONE_OK);
            run(p, s, RunStatus.DONE_OK, p.getStartedAt(), p.getStartedAt().plusSeconds(600));
        }
        return new Jeu(c, s);
    }

    private Production production(Chain c, LocalDate date, ProductionStatus statut) {
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(date);
        p.setStatus(statut);
        p.setStartedAt(Instant.now().minusSeconds(100));
        if (statut == ProductionStatus.DONE_OK || statut == ProductionStatus.DONE_KO) {
            p.setEndedAt(Instant.now().minusSeconds(10));
        }
        return productions.save(p);
    }

    private void run(Production p, ChainStep s, RunStatus statut, Instant debut, Instant fin) {
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(s.getJob());
        r.setStatus(statut);
        r.setAttempt(1);
        r.setStartedAt(debut);
        r.setEndedAt(fin);
        runs.save(r);
    }

    private void definir(Chain c, String json) throws Exception {
        mvc.perform(put("/api/v1/chains/{id}/echeances", c.getId()).contentType("application/json").content(json))
                .andExpect(status().isOk());
    }

    @Test
    void definitionsValideesRemplaceesEtAuditees() throws Exception {
        Jeu j = jeu("ECH-DEF");
        Calendar cal = new Calendar();
        cal.setEnvironment(j.chaine().getEnvironment());
        cal.setName("OUVRES");
        calendriers.save(cal);
        long version = chaines.findById(j.chaine().getId()).orElseThrow().getVersion();
        String url = "/api/v1/chains/{id}/echeances";
        for (String invalide : new String[]{"[{\"libelle\":\"x\",\"type\":\"AUTRE\"}]", "[{\"libelle\":\"x\",\"type\":\"HEURE\"}]",
                "[{\"libelle\":\"x\",\"type\":\"HEURE\",\"heure\":\"25:00\"}]", "[{\"libelle\":\"x\",\"type\":\"CYCLE\"}]",
                "[{\"libelle\":\"\",\"type\":\"CYCLE\",\"dureeMaxMs\":10}]",
                "[{\"libelle\":\"x\",\"type\":\"HEURE\",\"heure\":\"07:00\",\"calendrier\":\"INCONNU\"}]"}) {
            mvc.perform(put(url, j.chaine().getId()).contentType("application/json").content(invalide))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALIDE"));
        }
        definir(j.chaine(), "[{\"libelle\":\"Reporting direction\",\"type\":\"HEURE\",\"heure\":\"07:00\",\"decalageJours\":1,"
                + "\"calendrier\":\"OUVRES\"},{\"libelle\":\"Synchro\",\"type\":\"CYCLE\",\"dureeMaxMs\":900000}]");
        definir(j.chaine(), "[{\"libelle\":\"Reporting direction\",\"type\":\"HEURE\",\"heure\":\"07:00\",\"decalageJours\":1,"
                + "\"calendrier\":\"OUVRES\"}]");
        mvc.perform(get(url, j.chaine().getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").isNumber())
                .andExpect(jsonPath("$[0].heure").value("07:00"))
                .andExpect(jsonPath("$[0].decalageJours").value(1))
                .andExpect(jsonPath("$[0].calendrier").value("OUVRES"));
        assertThat(chaines.findById(j.chaine().getId()).orElseThrow().getVersion()).isEqualTo(version + 2);
        assertThat(audits.findAll()).filteredOn(a -> "UPDATE_ECHEANCES".equals(a.getAction())
                && ("chain " + j.chaine().getId()).equals(a.getTarget())).hasSize(2);
    }

    @Test
    void etatsDuJour() throws Exception {
        LocalDate aujourdhui = clock.today();
        // en cours : 100 s passées sur 600 attendues, limite demain 23:59 -> EN_COURS ; limite aujourd'hui 00:00 -> MANQUEE
        Jeu enCours = jeu("ECH-COURS");
        Production p = production(enCours.chaine(), aujourdhui, ProductionStatus.RUNNING);
        run(p, enCours.etape(), RunStatus.RUNNING, Instant.now().minusSeconds(100), null);
        definir(enCours.chaine(), "[{\"libelle\":\"Large\",\"type\":\"HEURE\",\"heure\":\"23:59\",\"decalageJours\":1},"
                + "{\"libelle\":\"Passee\",\"type\":\"HEURE\",\"heure\":\"00:00\"},"
                + "{\"libelle\":\"Occurrence\",\"type\":\"CYCLE\",\"dureeMaxMs\":3600000}]");
        // terminée OK : TENUE
        Jeu ok = jeu("ECH-OK");
        Production pok = production(ok.chaine(), aujourdhui, ProductionStatus.DONE_OK);
        run(pok, ok.etape(), RunStatus.DONE_OK, pok.getStartedAt(), pok.getEndedAt());
        definir(ok.chaine(), "[{\"libelle\":\"Fin\",\"type\":\"HEURE\",\"heure\":\"23:59\",\"decalageJours\":1}]");
        // en échec : estimation avec reprise immédiate
        Jeu ko = jeu("ECH-KO");
        Production pko = production(ko.chaine(), aujourdhui, ProductionStatus.DONE_KO);
        run(pko, ko.etape(), RunStatus.DONE_KO, pko.getStartedAt(), pko.getEndedAt());
        definir(ko.chaine(), "[{\"libelle\":\"Fin\",\"type\":\"HEURE\",\"heure\":\"23:59\",\"decalageJours\":1}]");

        mvc.perform(get("/api/v1/exploitation/echeances").param("environmentId", enCours.chaine().getEnvironmentId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.echeances", hasSize(3)))
                .andExpect(jsonPath("$.echeances[0].libelle").value("Passee"))
                .andExpect(jsonPath("$.echeances[0].etat").value("MANQUEE"))
                .andExpect(jsonPath("$.echeances[?(@.libelle=='Large')].etat").value("EN_COURS"))
                .andExpect(jsonPath("$.echeances[?(@.libelle=='Large')].avancement").value(0.0))
                .andExpect(jsonPath("$.echeances[?(@.libelle=='Occurrence')].etat").value("EN_COURS"));
        String json = mvc.perform(get("/api/v1/exploitation/echeances")
                        .param("environmentId", enCours.chaine().getEnvironmentId().toString()))
                .andReturn().getResponse().getContentAsString();
        java.util.List<String> fin = com.jayway.jsonpath.JsonPath.read(json, "$.echeances[?(@.libelle=='Large')].finEstimee");
        long restantS = java.time.Duration.between(Instant.now(), Instant.parse(fin.get(0))).toSeconds();
        assertThat(restantS).as("600 s prévues, 100 déjà passées").isBetween(480L, 510L);

        mvc.perform(get("/api/v1/exploitation/echeances").param("environmentId", ok.chaine().getEnvironmentId().toString()))
                .andExpect(jsonPath("$.echeances[0].etat").value("TENUE"))
                .andExpect(jsonPath("$.echeances[0].finReelle").isNotEmpty())
                .andExpect(jsonPath("$.echeances[0].avancement").value(1.0));
        mvc.perform(get("/api/v1/exploitation/echeances").param("environmentId", ko.chaine().getEnvironmentId().toString()))
                .andExpect(jsonPath("$.echeances[0].hypothese").value("REPRISE_MAINTENANT"))
                .andExpect(jsonPath("$.echeances[0].margeMs").isNumber());

        // la voie du plan porte l'heure limite la plus proche
        mvc.perform(get("/api/v1/exploitation/plan").param("environmentId", enCours.chaine().getEnvironmentId().toString()))
                .andExpect(jsonPath("$.voies[0].echeance").value(aujourdhui.atStartOfDay(clock.zone()).toInstant().toString()));
    }

    /** Un incident dont l'application a une échéance menacée porte l'impact ECHEANCE et passe en tête de la file. */
    @Test
    void impactEcheanceSurLesIncidents() throws Exception {
        LocalDate aujourdhui = clock.today();
        Jeu sans = jeu("ECH-INC-A");
        Production pa = production(sans.chaine(), aujourdhui, ProductionStatus.DONE_KO);
        run(pa, sans.etape(), RunStatus.DONE_KO, Instant.now().minusSeconds(7200), Instant.now().minusSeconds(7000));
        Jeu menace = jeu("ECH-INC-B");
        Production pb = production(menace.chaine(), aujourdhui, ProductionStatus.DONE_KO);
        run(pb, menace.etape(), RunStatus.DONE_KO, Instant.now().minusSeconds(60), Instant.now().minusSeconds(30));
        definir(menace.chaine(), "[{\"libelle\":\"Passee\",\"type\":\"HEURE\",\"heure\":\"00:00\"}]");

        mvc.perform(get("/api/v1/exploitation/incidents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incidents[0].reference.chaineId").value(menace.chaine().getId()))
                .andExpect(jsonPath("$.incidents[0].impacts[?(@.type=='ECHEANCE')].menace").value(true))
                .andExpect(jsonPath("$.incidents[0].impacts[?(@.type=='ECHEANCE')].echeance.etat").value("MANQUEE"));
    }
}
