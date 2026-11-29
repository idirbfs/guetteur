package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** File « À traiter » de l'écran Exploitation (#265), mode postgres. */
@SpringBootTest
@AutoConfigureMockMvc
class IncidentsTest {

    @Autowired MockMvc mvc;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;

    private class Jeu {
        final Chain chaine;
        final Production production;

        Jeu(String code, ProductionStatus statut, Duration depuisLeCreneau) {
            Environment e = new Environment();
            e.setCode(code);
            e = environments.save(e);
            Chain c = new Chain();
            c.setEnvironment(e);
            c.setName("APP-" + code);
            chaine = chaines.save(c);
            Production p = new Production();
            p.setChain(chaine);
            p.setDateProduction(LocalDate.now());
            p.setStatus(statut);
            p.setScheduledAt(Instant.now().minus(depuisLeCreneau));
            production = productions.save(p);
        }

        ChainStep etape(String nom, int essais) {
            Job j = new Job();
            j.setChainId(chaine.getId());
            j.setName(nom);
            j.setType(JobType.SHELL);
            j.setTaskPayload("true");
            j.setRetryCount(essais);
            j = jobs.save(j);
            ChainStep s = new ChainStep();
            s.setChain(chaine);
            s.setJob(j);
            s.setName(nom);
            return etapes.save(s);
        }

        void apres(ChainStep etape, ChainStep prerequis) {
            ChainDependency d = new ChainDependency();
            d.setStep(etape);
            d.setDependsOnStep(prerequis);
            d.setCondition(DependencyCondition.ON_SUCCESS);
            dependances.save(d);
        }

        Run run(ChainStep etape, RunStatus statut, String sortie) {
            Run r = new Run();
            r.setProduction(production);
            r.setChainStep(etape);
            r.setJob(etape.getJob());
            r.setStatus(statut);
            r.setAttempt(statut == RunStatus.DONE_KO ? 3 : 0);
            r.setExitCode(statut == RunStatus.DONE_KO ? 255 : null);
            r.setOutputRef(sortie);
            if (statut == RunStatus.DONE_KO || statut == RunStatus.SKIPPED) {
                r.setStartedAt(Instant.now().minusSeconds(300));
                r.setEndedAt(Instant.now().minusSeconds(120));
            }
            return runs.save(r);
        }
    }

    @Test
    void echecAvecImpactsEtGestes() throws Exception {
        Jeu j = new Jeu("INC-KO", ProductionStatus.DONE_KO, Duration.ofHours(2));
        ChainStep export = j.etape("EXPORT_COMPTA", 2);
        ChainStep envoi = j.etape("ENVOI", 0);
        ChainStep archive = j.etape("ARCHIVE", 0);
        j.apres(envoi, export);
        j.apres(archive, envoi);
        Run ko = j.run(export, RunStatus.DONE_KO, "connexion...\nERREUR canal SFTP fermé\n\n");
        j.run(envoi, RunStatus.SKIPPED, null);
        j.run(archive, RunStatus.SKIPPED, null);

        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.miseAJour").isNotEmpty())
                .andExpect(jsonPath("$.incidents", hasSize(1)))
                .andExpect(jsonPath("$.incidents[0].runId").value(ko.getId()))
                .andExpect(jsonPath("$.incidents[0].statut").value("DONE_KO"))
                .andExpect(jsonPath("$.incidents[0].reference.application").value("APP-INC-KO"))
                .andExpect(jsonPath("$.incidents[0].reference.environnement").value("INC-KO"))
                .andExpect(jsonPath("$.incidents[0].reference.job").value("EXPORT_COMPTA"))
                .andExpect(jsonPath("$.incidents[0].reference.productionId").value(j.production.getId()))
                .andExpect(jsonPath("$.incidents[0].tentative").value(3))
                .andExpect(jsonPath("$.incidents[0].tentativesMax").value(3))
                .andExpect(jsonPath("$.incidents[0].codeSortie").value(255))
                .andExpect(jsonPath("$.incidents[0].message").value("ERREUR canal SFTP fermé"))
                .andExpect(jsonPath("$.incidents[0].actionConseillee").value("REPRENDRE"))
                .andExpect(jsonPath("$.incidents[0].impacts[0].type").value("BLOQUE_JOBS"))
                .andExpect(jsonPath("$.incidents[0].impacts[0].jobs", contains("ARCHIVE", "ENVOI")))
                .andExpect(jsonPath("$.incidents[0].attentes", hasSize(0)))
                .andExpect(jsonPath("$.incidents[0].gestes", hasSize(10)))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='FORCER')].permis").value(true))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='REPRENDRE')].permis").value(true))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='SAUTER')].permis").value(false))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='SAUTER')].raison").isNotEmpty());
    }

    /** Une attente en retard est un incident ; ce qui attend encore un prérequis de la chaîne ne l'est pas. */
    @Test
    void attentesEnRetard() throws Exception {
        Jeu j = new Jeu("INC-ATT", ProductionStatus.RUNNING, Duration.ofHours(1));
        ChainStep tete = j.etape("TETE", 0);
        ChainStep suite = j.etape("SUITE", 0);
        ChainStep retenu = j.etape("RETENU", 0);
        j.apres(suite, tete);
        Run attente = j.run(tete, RunStatus.WAITING, null);
        j.run(suite, RunStatus.WAITING, null);
        Run held = j.run(retenu, RunStatus.HELD, null);

        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incidents[*].runId", containsInAnyOrder(attente.getId().intValue(), held.getId().intValue())))
                .andExpect(jsonPath("$.incidents[?(@.statut=='HELD')].attentes[0].type").value("RETENU"))
                .andExpect(jsonPath("$.incidents[?(@.statut=='HELD')].gestes[?(@.action=='LIBERER')].permis").value(true))
                .andExpect(jsonPath("$.incidents[?(@.statut=='WAITING')].impacts[0].jobs[0]").value("SUITE"));

        // créneau récent : rien à traiter
        Jeu recent = new Jeu("INC-REC", ProductionStatus.RUNNING, Duration.ofMinutes(2));
        recent.run(recent.etape("X", 0), RunStatus.WAITING, null);
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", recent.chaine.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.incidents", hasSize(0)));
    }

    /** Lancer sans attendre (mode postgres) : WAITING -> PENDING malgré le prérequis, la production démarre. */
    @Test
    void lancerSansAttendre() throws Exception {
        Jeu j = new Jeu("INC-LANCER", ProductionStatus.PENDING, Duration.ofHours(1));
        ChainStep tete = j.etape("TETE", 0);
        ChainStep suite = j.etape("SUITE", 0);
        j.apres(suite, tete);
        j.run(tete, RunStatus.WAITING, null);
        Run r = j.run(suite, RunStatus.WAITING, null);
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='LANCER')].permis").value(true));
        mvc.perform(post("/api/v1/runs/{id}/start-now", r.getId()).contentType("application/json").content("{\"motif\":\"m\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PENDING"));
        org.assertj.core.api.Assertions.assertThat(productions.findById(j.production.getId()).orElseThrow().getStatus())
                .isEqualTo(ProductionStatus.RUNNING);
        mvc.perform(post("/api/v1/runs/{id}/start-now", r.getId()).contentType("application/json").content("{\"motif\":\"m\"}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ETAT_CHANGE"));
    }

    /** Dépassement de durée (#271) : au-delà de 2 × la durée prévue, ou de 4 h sans durée prévue. */
    @Test
    void depassementDeDuree() throws Exception {
        Jeu ref = new Jeu("INC-DEP", ProductionStatus.RUNNING, Duration.ofHours(3));
        ChainStep e = ref.etape("NETTOYAGE", 0);
        for (int i = 0; i < 3; i++) {
            Jeu passe = new Jeu("INC-DEP-" + i, ProductionStatus.DONE_OK, Duration.ofDays(i + 1));
            Run ok = new Run();
            ok.setProduction(passe.production);
            ok.setChainStep(e);
            ok.setJob(e.getJob());
            ok.setStatus(RunStatus.DONE_OK);
            ok.setAttempt(1);
            ok.setStartedAt(Instant.now().minus(Duration.ofDays(i + 1)));
            ok.setEndedAt(Instant.now().minus(Duration.ofDays(i + 1)).plusSeconds(60));
            runs.save(ok);
        }
        Run long1 = enCours(ref, e, Duration.ofHours(3));
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", ref.chaine.getId().toString()))
                .andExpect(jsonPath("$.incidents", hasSize(1)))
                .andExpect(jsonPath("$.incidents[0].runId").value(long1.getId()))
                .andExpect(jsonPath("$.incidents[0].statut").value("RUNNING"))
                .andExpect(jsonPath("$.incidents[0].dureePrevueMs").value(60000))
                .andExpect(jsonPath("$.incidents[0].gestes[?(@.action=='ARRETER')].permis").value(true));

        // sans durée prévue : incident au-delà de 4 h seulement
        Jeu sans = new Jeu("INC-DEP-SANS", ProductionStatus.RUNNING, Duration.ofHours(6));
        Run tresLong = enCours(sans, sans.etape("A", 0), Duration.ofHours(5));
        enCours(sans, sans.etape("B", 0), Duration.ofHours(1));
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", sans.chaine.getId().toString()))
                .andExpect(jsonPath("$.incidents", hasSize(1)))
                .andExpect(jsonPath("$.incidents[0].runId").value(tresLong.getId()))
                .andExpect(jsonPath("$.incidents[0].dureePrevueMs").value(0));
    }

    private Run enCours(Jeu j, ChainStep e, Duration depuis) {
        Run r = new Run();
        r.setProduction(j.production);
        r.setChainStep(e);
        r.setJob(e.getJob());
        r.setStatus(RunStatus.RUNNING);
        r.setAttempt(1);
        r.setStartedAt(Instant.now().minus(depuis));
        return runs.save(r);
    }

    /** Une relance en mode postgres crée un nouveau run : seul le dernier run de l'étape compte. */
    @Test
    void seulLeDernierRunDeLEtapeCompte() throws Exception {
        Jeu j = new Jeu("INC-RELANCE", ProductionStatus.RUNNING, Duration.ofMinutes(5));
        ChainStep e = j.etape("E", 0);
        j.run(e, RunStatus.DONE_KO, "boum");
        j.run(e, RunStatus.RUNNING, null);
        mvc.perform(get("/api/v1/exploitation/incidents").param("chainId", j.chaine.getId().toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.incidents", hasSize(0)));
    }
}
