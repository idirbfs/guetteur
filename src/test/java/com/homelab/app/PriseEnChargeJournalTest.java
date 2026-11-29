package com.homelab.app;

import com.homelab.app.domain.AuditLog;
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
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Prise en charge d'un incident, journal d'exploitation et événements du moteur (#266), mode postgres. */
@SpringBootTest
@AutoConfigureMockMvc
class PriseEnChargeJournalTest {

    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired AuditLogRepository audits;
    @Autowired RunStateService runState;

    private record Jeu(Chain chaine, Production production, Run run) {
    }

    private Jeu jeu(String code, RunStatus statut, int essais) {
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
        j.setRetryCount(essais);
        j = jobs.save(j);
        ChainStep s = new ChainStep();
        s.setChain(c);
        s.setJob(j);
        s.setName("E");
        s = etapes.save(s);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.now());
        p.setStatus(statut == RunStatus.DONE_KO ? ProductionStatus.DONE_KO : ProductionStatus.RUNNING);
        p.setScheduledAt(Instant.now().minusSeconds(7200));
        p = productions.save(p);
        Run r = new Run();
        r.setProduction(p);
        r.setChainStep(s);
        r.setJob(j);
        r.setStatus(statut);
        r.setAttempt(statut == RunStatus.DONE_KO ? 1 : 1 + essais);
        r.setStartedAt(Instant.now().minusSeconds(60));
        if (statut == RunStatus.DONE_KO) {
            r.setEndedAt(Instant.now().minusSeconds(30));
        }
        r = runs.save(r);
        return new Jeu(c, p, r);
    }

    @Test
    void prendreRendreEtReprendreLaMain() throws Exception {
        Jeu j = jeu("PEC", RunStatus.DONE_KO, 0);
        String url = "/api/v1/exploitation/incidents/{id}/prise-en-charge";
        mvc.perform(put(url, j.run().getId()).header("X-Operator", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.par.login").value("alice"))
                .andExpect(jsonPath("$.le").isNotEmpty());
        mvc.perform(put(url, j.run().getId()).header("X-Operator", "alice")).andExpect(status().isOk());
        mvc.perform(put(url, j.run().getId()).header("X-Operator", "bob"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("PRIS_PAR_AUTRE"));

        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine().getId().toString())
                        .header("X-Operator", "alice"))
                .andExpect(jsonPath("$.incidents[0].priseEnCharge.par.login").value("alice"))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='RENDRE')].permis").value(true))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='PRENDRE')].permis").value(false));

        mvc.perform(put(url, j.run().getId()).header("X-Operator", "bob").contentType("application/json")
                        .content("{\"forcer\":true}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.par.login").value("bob"));
        mvc.perform(delete(url, j.run().getId()).header("X-Operator", "alice"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("DROIT_MANQUANT"));
        mvc.perform(delete(url, j.run().getId()).header("X-Operator", "bob")).andExpect(status().isNoContent());
        mvc.perform(delete(url, j.run().getId()).header("X-Operator", "bob")).andExpect(status().isNotFound());
        mvc.perform(put(url, 987654321L).header("X-Operator", "bob")).andExpect(status().isNotFound());
        // un run qui tourne normalement n'est pas un incident (#271)
        Jeu enCours = jeu("PEC-RUN", RunStatus.RUNNING, 0);
        mvc.perform(put(url, enCours.run().getId()).header("X-Operator", "bob"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));

        mvc.perform(get("/api/v1/exploitation/journal").param("chainId", j.chaine().getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entrees[*].action", contains("RENDRE_LA_MAIN", "PRISE_EN_CHARGE", "PRISE_EN_CHARGE")))
                .andExpect(jsonPath("$.entrees[0].auteur.systeme").value(false))
                .andExpect(jsonPath("$.entrees[0].auteur.login").value("bob"))
                .andExpect(jsonPath("$.entrees[0].cible.chaineId").value(j.chaine().getId()))
                .andExpect(jsonPath("$.entrees[0].cible.job").value("JOB-PEC"))
                .andExpect(jsonPath("$.entrees[0].cible.productionId").value(j.production().getId()))
                .andExpect(jsonPath("$.entrees[0].cible.dateProduction").value(LocalDate.now().toString()));
    }

    @Test
    void journalDesGestesAvecMotifEtPagination() throws Exception {
        Jeu j = jeu("JRN", RunStatus.DONE_KO, 0);
        mvc.perform(put("/api/v1/exploitation/incidents/{id}/prise-en-charge", j.run().getId()).header("X-Operator", "carole"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/runs/{id}/force-ok", j.run().getId()).header("X-Operator", "carole")
                        .contentType("application/json").content("{\"motif\":\"fichier rejoué à la main\"}"))
                .andExpect(status().isOk());
        // le run n'est plus un incident : plus de prise en charge possible (#271)
        mvc.perform(put("/api/v1/exploitation/incidents/{id}/prise-en-charge", j.run().getId()).header("X-Operator", "dan"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));

        String premiere = mvc.perform(get("/api/v1/exploitation/journal").param("chainId", j.chaine().getId().toString())
                        .param("taille", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entrees", hasSize(1)))
                .andExpect(jsonPath("$.entrees[0].action").value("FORCAGE_OK"))
                .andExpect(jsonPath("$.entrees[0].motif").value("fichier rejoué à la main"))
                .andExpect(jsonPath("$.entrees[0].cible.jobId").value(j.run().getJob().getId()))
                .andExpect(jsonPath("$.suivant").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        String curseur = com.jayway.jsonpath.JsonPath.read(premiere, "$.suivant");
        mvc.perform(get("/api/v1/exploitation/journal").param("chainId", j.chaine().getId().toString())
                        .param("taille", "1").param("curseur", curseur))
                .andExpect(jsonPath("$.entrees[0].action").value("PRISE_EN_CHARGE"))
                .andExpect(jsonPath("$.suivant").isEmpty());
        // avant le début de la journée : rien
        mvc.perform(get("/api/v1/exploitation/journal").param("chainId", j.chaine().getId().toString())
                        .param("depuis", Instant.now().plusSeconds(3600).toString()))
                .andExpect(jsonPath("$.entrees", hasSize(0)));
        mvc.perform(get("/api/v1/exploitation/journal").param("taille", "500"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALIDE"));
    }

    /** Dernière tentative d'un job à nouveaux essais : événement du moteur ABANDON_DERNIER_ESSAI au journal. */
    @Test
    void abandonApresLeDernierEssai() throws Exception {
        Jeu j = jeu("ABANDON", RunStatus.RUNNING, 2);
        runState.handleFailure(runs.findById(j.run().getId()).orElseThrow(), 1, "ko");
        assertThat(runs.findById(j.run().getId()).orElseThrow().getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(audits.findAll()).filteredOn(a -> "ABANDON_DERNIER_ESSAI".equals(a.getAction())
                        && j.run().getId().equals(a.getRunId()))
                .singleElement().satisfies((AuditLog a) -> {
                    assertThat(a.isSysteme()).isTrue();
                    assertThat(a.getChainId()).isEqualTo(j.chaine().getId());
                    assertThat(a.getProductionId()).isEqualTo(j.production().getId());
                });
        mvc.perform(get("/api/v1/exploitation/journal").param("chainId", j.chaine().getId().toString()))
                .andExpect(jsonPath("$.entrees[0].action").value("ABANDON_DERNIER_ESSAI"))
                .andExpect(jsonPath("$.entrees[0].auteur.systeme").value(true));

        // sans nouveaux essais prévus, un échec n'est pas un « abandon »
        Jeu simple = jeu("SANS-ESSAI", RunStatus.RUNNING, 0);
        runState.handleFailure(runs.findById(simple.run().getId()).orElseThrow(), 1, "ko");
        assertThat(audits.findAll()).noneMatch(a -> "ABANDON_DERNIER_ESSAI".equals(a.getAction())
                && simple.run().getId().equals(a.getRunId()));
    }

    /** Trame du contrat : {"type","chainId","runId","ts"}, rien d'autre. */
    @Test
    void trameIncidentUpdated() {
        String json = com.homelab.app.tempsreel.EvenementTempsReel.incident(7L, 42L, "ENV")
                .avecTs(Instant.parse("2026-11-29T08:00:00Z")).versJson();
        assertThat(json).isEqualTo("{\"type\":\"INCIDENT_UPDATED\",\"chainId\":7,\"runId\":42,\"ts\":\"2026-11-29T08:00:00Z\"}");
    }
}
