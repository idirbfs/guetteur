package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Publication d'une conception (PUT /chains/{id}/design) : application de l'état voulu (étapes, jobs,
 * liens) en une transaction, après validation complète du corps. Les gardes (version, productions en
 * cours) sont couvertes par {@link ChainDesignGuardTest}.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ChainDesignApplyTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    // ---- Création, retrait, suppression ----

    @Test
    void creeEtapesEtLiensAvecRefs() throws Exception {
        Environment app = application("DA-CREE");
        Job job = job(app, "extraire");
        Chain chain = chaine(app, "cree");

        JsonNode reponse = publier(chain, 0, List.of(
                        etapeNouvelle("a", "A", jobParId(job)),
                        etapeNouvelle("b", "B", jobParId(job)),
                        etapeNouvelle("c", "C", jobParId(job))),
                List.of(lien("a", "b", "ON_FAILURE"), lien("a", "c", "ALWAYS")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.steps.length()").value(3))
                .andExpect(jsonPath("$.steps[0].ref").value("a"))
                .andExpect(jsonPath("$.steps[2].ref").value("c"))
                .andExpect(jsonPath("$.steps[0].jobId").value(job.getId()))
                .andReturn().getResponse().getContentAsString().transform(this::lire);

        Map<String, Long> ids = idsParRef(reponse);
        assertThat(ids.values()).doesNotContainNull().doesNotHaveDuplicates();
        List<ChainStep> etapes = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId());
        assertThat(etapes).extracting(ChainStep::getName).containsExactly("A", "B", "C");
        assertThat(etapes).extracting(ChainStep::getOrderHint).containsExactly(0, 1, 2);
        assertThat(etapes).extracting(ChainStep::getId).containsExactly(ids.get("a"), ids.get("b"), ids.get("c"));
        assertThat(liens(chain)).containsExactlyInAnyOrder(
                ids.get("a") + ">" + ids.get("b") + ":ON_FAILURE",
                ids.get("a") + ">" + ids.get("c") + ":ALWAYS");
        assertThat(version(chain)).isEqualTo(1L);
    }

    @Test
    void etapeAbsenteSansHistoriqueEstSupprimee() throws Exception {
        Environment app = application("DA-SUPPR");
        Job job = job(app, "j");
        Chain chain = chaine(app, "suppr");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);

        publier(chain, 0, List.of(etapeExistante("a", a, "A", jobParId(job))), List.of())
                .andExpect(status().isOk());

        assertThat(stepRepository.findById(b.getId())).isEmpty();
        assertThat(stepRepository.findById(a.getId())).isPresent();
        assertThat(dependencyRepository.findByStepChainId(chain.getId())).isEmpty();
    }

    @Test
    void toutesLesEtapesRetireesDonneUnGrapheVide() throws Exception {
        Environment app = application("DA-VIDE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "vide");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        historique(chain, a, b);

        mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps.length()").value(0));

        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/dependencies"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId()))
                .hasSize(2).allMatch(ChainStep::isRetired);
        assertThat(dependencyRepository.findByStepChainId(chain.getId())).hasSize(1);
    }

    @Test
    void etapeAbsenteAvecRunsEstRetiree() throws Exception {
        Environment app = application("DA-RETIRE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "retire");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        ChainStep c = etape(chain, job, "C");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        dependance(c, b, DependencyCondition.ON_SUCCESS);
        historique(chain, b);

        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A", jobParId(job)),
                        etapeExistante("c", c, "C", jobParId(job))),
                List.of(lien("a", "c", null)))
                .andExpect(status().isOk());

        ChainStep relue = stepRepository.findById(b.getId()).orElseThrow();
        assertThat(relue.isRetired()).isTrue();
        assertThat(liens(chain)).containsExactlyInAnyOrder(
                a.getId() + ">" + b.getId() + ":ON_SUCCESS",
                b.getId() + ">" + c.getId() + ":ON_SUCCESS",
                a.getId() + ">" + c.getId() + ":ON_SUCCESS");
        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/steps"))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].name").value("A"))
                .andExpect(jsonPath("$[1].name").value("C"));
        mvc.perform(get("/api/v1/chains/" + chain.getId() + "/dependencies"))
                .andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void nomReutiliseApresRetrait() throws Exception {
        Environment app = application("DA-NOM");
        Job job = job(app, "j");
        Chain chain = chaine(app, "nom");
        ChainStep ancienne = etape(chain, job, "extraire");
        historique(chain, ancienne);

        JsonNode reponse = publier(chain, 0, List.of(etapeNouvelle("n", "extraire", jobParId(job))), List.of())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString().transform(this::lire);

        Long nouvelleId = idsParRef(reponse).get("n");
        assertThat(nouvelleId).isNotEqualTo(ancienne.getId());
        assertThat(stepRepository.findById(ancienne.getId()).orElseThrow().isRetired()).isTrue();
        assertThat(stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()))
                .extracting(ChainStep::getId, ChainStep::getName)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(nouvelleId, "extraire"));
    }

    @Test
    void etapeExistanteRenommeeEtChangeDeJob() throws Exception {
        Environment app = application("DA-RENOM");
        Job j1 = job(app, "j1");
        Job j2 = job(app, "j2");
        Chain chain = chaine(app, "renom");
        ChainStep a = etape(chain, j1, "A");
        ChainStep b = etape(chain, j1, "B");

        publier(chain, 0, List.of(
                        etapeExistante("b", b, "B", jobParId(j1)),
                        etapeExistante("a", a, "A-renommee", jobParId(j2))),
                List.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[1].id").value(a.getId()))
                .andExpect(jsonPath("$.steps[1].jobId").value(j2.getId()));

        ChainStep relue = stepRepository.findById(a.getId()).orElseThrow();
        assertThat(relue.getName()).isEqualTo("A-renommee");
        assertThat(relue.getJob().getId()).isEqualTo(j2.getId());
        assertThat(relue.getOrderHint()).isEqualTo(1);
        assertThat(stepRepository.findById(b.getId()).orElseThrow().getOrderHint()).isZero();
    }

    // ---- Liens ----

    @Test
    void conditionDUnLienExistantModifiee() throws Exception {
        Environment app = application("DA-COND");
        Job job = job(app, "j");
        Chain chain = chaine(app, "cond");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        ChainDependency dep = dependance(b, a, DependencyCondition.ON_SUCCESS);

        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A", jobParId(job)),
                        etapeExistante("b", b, "B", jobParId(job))),
                List.of(lien("a", "b", "ON_FAILURE")))
                .andExpect(status().isOk());

        List<ChainDependency> deps = dependencyRepository.findByStepChainId(chain.getId());
        assertThat(deps).hasSize(1);
        assertThat(deps.get(0).getId()).as("même ligne mise à jour").isEqualTo(dep.getId());
        assertThat(deps.get(0).getCondition()).isEqualTo(DependencyCondition.ON_FAILURE);
    }

    @Test
    void lienAbsentDuCorpsEstSupprime() throws Exception {
        Environment app = application("DA-LIEN-SUPPR");
        Job job = job(app, "j");
        Chain chain = chaine(app, "lien-suppr");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);

        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A", jobParId(job)),
                        etapeExistante("b", b, "B", jobParId(job))),
                List.of())
                .andExpect(status().isOk());

        assertThat(dependencyRepository.findByStepChainId(chain.getId())).isEmpty();
    }

    // ---- Validation : 400 sans rien modifier ----

    @Test
    void cycleRefuseSansRienModifier() throws Exception {
        Environment app = application("DA-CYCLE");
        Job job = job(app, "j");
        Chain chain = chaine(app, "cycle");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        String avant = etatDeLaBase(chain, app);

        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A2", jobParId(job)),
                        etapeExistante("b", b, "B2", jobParId(job)),
                        etapeNouvelle("c", "C", jobParId(job))),
                List.of(lien("a", "b", null), lien("b", "c", null), lien("c", "a", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems.length()").value(1))
                .andExpect(jsonPath("$.problems[0].ref").value("c>a"))
                .andExpect(jsonPath("$.error").isNotEmpty());

        assertThat(etatDeLaBase(chain, app)).isEqualTo(avant);
    }

    @Test
    void refDupliqueeRefusee() throws Exception {
        Environment app = application("DA-REFDUP");
        Job job = job(app, "j");
        Chain chain = chaine(app, "refdup");
        String avant = etatDeLaBase(chain, app);

        publier(chain, 0, List.of(
                        etapeNouvelle("x", "X1", jobParId(job)),
                        etapeNouvelle("x", "X2", jobParId(job))),
                List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("x"))
                .andExpect(jsonPath("$.problems[0].field").value("ref"));

        assertThat(etatDeLaBase(chain, app)).isEqualTo(avant);
    }

    @Test
    void lienVersRefInconnueRefuse() throws Exception {
        Environment app = application("DA-REFINC");
        Job job = job(app, "j");
        Chain chain = chaine(app, "refinc");
        String avant = etatDeLaBase(chain, app);

        publier(chain, 0, List.of(etapeNouvelle("a", "A", jobParId(job))), List.of(lien("a", "zz", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("a>zz"))
                .andExpect(jsonPath("$.problems[0].field").value("toRef"));

        assertThat(etatDeLaBase(chain, app)).isEqualTo(avant);
    }

    @Test
    void tousLesProblemesRemontesEnUneReponse() throws Exception {
        Environment app = application("DA-MULTI");
        Job job = job(app, "j");
        Chain chain = chaine(app, "multi");
        Chain autre = chaine(app, "multi-autre");
        ChainStep etrangere = etape(autre, job, "E");
        String avant = etatDeLaBase(chain, app);

        Map<String, Object> champsInvalides = champs(app, "nouveau", "echo");
        champsInvalides.put("timeoutSeconds", 0);
        champsInvalides.put("retryCount", -1);
        champsInvalides.put("type", null);

        publier(chain, 0, List.of(
                        etapeNouvelle("vide", " ", jobParId(job)),
                        etapeNouvelle("inc", "Inconnu", Map.of("id", 987654321L)),
                        etapeNouvelle("champs", "Champs", Map.of("fields", champsInvalides)),
                        etapeExistante("etr", etrangere, "E", jobParId(job)),
                        etapeNouvelle("sansjob", "Sans job", null)),
                List.of(lien("vide", "vide", null), lien("vide", "inc", null), lien("vide", "inc", "ALWAYS")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[?(@.ref == 'vide' && @.field == 'name')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'inc' && @.field == 'job.id')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'champs' && @.field == 'job.timeoutSeconds')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'champs' && @.field == 'job.retryCount')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'champs' && @.field == 'job.type')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'etr' && @.field == 'id')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'sansjob' && @.field == 'job')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'vide>vide')]").exists())
                .andExpect(jsonPath("$.problems[?(@.ref == 'vide>inc')]").exists());

        assertThat(etatDeLaBase(chain, app)).isEqualTo(avant);
    }

    @Test
    void publicationEnEchecLaisseLaBaseStrictementInchangee() throws Exception {
        Environment app = application("DA-ATOM");
        Job job = job(app, "j");
        Chain chain = chaine(app, "atom");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        ChainStep c = etape(chain, job, "C");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        dependance(c, b, DependencyCondition.ALWAYS);
        historique(chain, b);
        String avant = etatDeLaBase(chain, app);
        long jobsAvant = jobRepository.count();

        // tout est valide (renommage, job modifié, job créé, étape retirée, étape supprimée, liens)
        // sauf le dernier lien qui ferme un cycle : rien ne doit être écrit
        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A-renommee",
                                Map.of("id", job.getId(), "fields", champs(app, "j", "echo modifie"))),
                        etapeNouvelle("n", "N", Map.of("fields", champs(app, "j-neuf", "echo neuf")))),
                List.of(lien("a", "n", "ON_FAILURE"), lien("n", "a", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("n>a"));

        assertThat(etatDeLaBase(chain, app)).isEqualTo(avant);
        assertThat(jobRepository.count()).isEqualTo(jobsAvant);
    }

    // ---- Jobs ----

    @Test
    void jobCreeDansLaPublication() throws Exception {
        Environment app = application("DA-JOBNEUF");
        Chain chain = chaine(app, "jobneuf");

        JsonNode reponse = publier(chain, 0, List.of(
                        etapeNouvelle("a", "A", Map.of("fields", champs(app, "nouveau-job", "echo neuf")))),
                List.of())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString().transform(this::lire);

        long jobId = reponse.at("/steps/0/jobId").asLong();
        Job cree = jobRepository.findById(jobId).orElseThrow();
        assertThat(cree.getName()).isEqualTo("nouveau-job");
        assertThat(cree.getTaskPayload()).isEqualTo("echo neuf");
        assertThat(cree.getChainId()).isEqualTo(chain.getId());
        ChainStep etape = stepRepository.findById(reponse.at("/steps/0/id").asLong()).orElseThrow();
        assertThat(etape.getJob().getId()).isEqualTo(jobId);
    }

    @Test
    void jobNonPartageModifieDirectement() throws Exception {
        Environment app = application("DA-JOBMODIF");
        Job job = job(app, "j");
        Chain chain = chaine(app, "jobmodif");
        ChainStep a = etape(chain, job, "A");
        Map<String, Object> f = champs(app, "j", "echo modifie");
        f.put("timeoutSeconds", 120);

        publier(chain, 0, List.of(etapeExistante("a", a, "A", Map.of("id", job.getId(), "fields", f))), List.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[0].jobId").value(job.getId()));

        Job relu = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(relu.getTaskPayload()).isEqualTo("echo modifie");
        assertThat(relu.getTimeoutSeconds()).isEqualTo(120);
    }

    @Test
    void permutationDeNomsEntreDeuxJobsEstAcceptee() throws Exception {
        Environment app = application("DA-PERMUT");
        Chain chain = chaine(app, "permut");
        Job ja = jobDe(chain, "alpha");
        Job jb = jobDe(chain, "beta");
        ChainStep a = etape(chain, ja, "A");
        ChainStep b = etape(chain, jb, "B");

        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A", Map.of("id", ja.getId(), "fields", champs(app, "beta", "echo ok"))),
                        etapeExistante("b", b, "B", Map.of("id", jb.getId(), "fields", champs(app, "alpha", "echo ok")))),
                List.of())
                .andExpect(status().isOk());

        assertThat(jobRepository.findById(ja.getId()).orElseThrow().getName()).isEqualTo("beta");
        assertThat(jobRepository.findById(jb.getId()).orElseThrow().getName()).isEqualTo("alpha");
    }

    @Test
    void renommerUnJobVersLeNomDUnAutreQuiResteEstToujoursRefuse() throws Exception {
        Environment app = application("DA-PERMUT-KO");
        Chain chain = chaine(app, "permut-ko");
        Job ja = jobDe(chain, "alpha");
        Job jb = jobDe(chain, "beta");
        ChainStep a = etape(chain, ja, "A");
        ChainStep b = etape(chain, jb, "B");

        publier(chain, 0, List.of(
                        etapeExistante("a", a, "A", Map.of("id", ja.getId(), "fields", champs(app, "beta", "echo ok"))),
                        etapeExistante("b", b, "B", jobParId(jb))),
                List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.name"));
    }

    @Test
    void jobDUneAutreApplicationRefuse400() throws Exception {
        Environment app = application("DA-PARTAGE");
        Chain autre = chaine(app, "autre");
        Job etranger = job(app, "job-etranger"); // créé avec la chaîne « autre » (première chaîne de l'application)
        Chain editee = chaine(app, "editee");
        ChainStep e1 = etape(editee, jobDe(editee, "propre"), "E1");
        String avant = etatDeLaBase(editee, app);

        publier(editee, 0, List.of(etapeExistante("s1", e1, "E1",
                        Map.of("id", etranger.getId(), "fields", champs(app, "job-etranger", "echo modifie")))),
                List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("s1"))
                .andExpect(jsonPath("$.problems[0].field").value("job.id"));

        assertThat(etatDeLaBase(editee, app)).isEqualTo(avant);
        assertThat(jobRepository.findById(etranger.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo ok");
        assertThat(etranger.getChainId()).isEqualTo(autre.getId());
    }

    @Test
    void confirmSharedEstAccepteMaisSansObjet() throws Exception {
        Environment app = application("DA-PARTAGE-OK");
        Job job = job(app, "job-propre");
        Chain editee = chaine(app, "editee");
        ChainStep e1 = etape(editee, job, "E1");

        publier(editee, 0, List.of(etapeExistante("s1", e1, "E1", Map.of("id", job.getId(),
                        "confirmShared", true, "fields", champs(app, "job-propre", "echo modifie")))),
                List.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[0].jobId").value(job.getId()));

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getTaskPayload()).isEqualTo("echo modifie");
    }

    @Test
    void jobPartageDupliqueCreeUneCopie() throws Exception {
        Environment app = application("DA-COPIE");
        Job partage = job(app, "job-partage");
        Chain editee = chaine(app, "editee");
        ChainStep e1 = etape(editee, partage, "E1");

        JsonNode reponse = publier(editee, 0, List.of(etapeExistante("s1", e1, "E1", Map.of("id", partage.getId(),
                        "duplicate", true, "fields", champs(app, "job-partage", "echo copie")))),
                List.of())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString().transform(this::lire);

        long copieId = reponse.at("/steps/0/jobId").asLong();
        assertThat(copieId).isNotEqualTo(partage.getId());
        Job copie = jobRepository.findById(copieId).orElseThrow();
        assertThat(copie.getName()).isEqualTo("job-partage (copie)");
        assertThat(copie.getTaskPayload()).isEqualTo("echo copie");
        assertThat(copie.getChainId()).isEqualTo(editee.getId());
        Job origine = jobRepository.findById(partage.getId()).orElseThrow();
        assertThat(origine.getName()).isEqualTo("job-partage");
        assertThat(origine.getTaskPayload()).isEqualTo("echo ok");
        assertThat(stepRepository.findById(e1.getId()).orElseThrow().getJob().getId()).isEqualTo(copieId);
    }

    @Test
    void copieNumeroteeSiLeNomExisteDeja() throws Exception {
        Environment app = application("DA-COPIE2");
        Job partage = job(app, "job-partage");
        job(app, "job-partage (copie)");
        Chain editee = chaine(app, "editee");
        ChainStep e1 = etape(editee, partage, "E1");

        JsonNode reponse = publier(editee, 0, List.of(etapeExistante("s1", e1, "E1", Map.of("id", partage.getId(),
                        "duplicate", true, "fields", champs(app, "job-partage", "echo copie")))),
                List.of())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString().transform(this::lire);

        Job copie = jobRepository.findById(reponse.at("/steps/0/jobId").asLong()).orElseThrow();
        assertThat(copie.getName()).isEqualTo("job-partage (copie 2)");
    }

    @Test
    void dupliquerUnJobUtiliseParUneSeuleChaineCreeAussiUneCopie() throws Exception {
        // job utilisé par deux étapes de la même chaîne et par aucune autre : « dupliquer pour cette
        // étape » ne doit pas modifier le job en place (ce qui changerait aussi l'autre étape)
        Environment app = application("DA-COPIE-SEULE");
        Job job = job(app, "job-local");
        Chain chain = chaine(app, "seule");
        ChainStep e1 = etape(chain, job, "E1");
        ChainStep e2 = etape(chain, job, "E2");

        JsonNode reponse = publier(chain, 0, List.of(
                        etapeExistante("s1", e1, "E1", Map.of("id", job.getId(),
                                "duplicate", true, "fields", champs(app, "job-local", "echo copie"))),
                        etapeExistante("s2", e2, "E2", jobParId(job))),
                List.of())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString().transform(this::lire);

        long copieId = reponse.at("/steps/0/jobId").asLong();
        assertThat(copieId).isNotEqualTo(job.getId());
        Job copie = jobRepository.findById(copieId).orElseThrow();
        assertThat(copie.getName()).isEqualTo("job-local (copie)");
        assertThat(copie.getTaskPayload()).isEqualTo("echo copie");
        Job origine = jobRepository.findById(job.getId()).orElseThrow();
        assertThat(origine.getName()).isEqualTo("job-local");
        assertThat(origine.getTaskPayload()).isEqualTo("echo ok");
        assertThat(stepRepository.findById(e1.getId()).orElseThrow().getJob().getId()).isEqualTo(copieId);
        assertThat(stepRepository.findById(e2.getId()).orElseThrow().getJob().getId()).isEqualTo(job.getId());
    }

    @Test
    void jobRenvoyeInchangeNEstPasModifie() throws Exception {
        Environment app = application("DA-INCHANGE");
        Job partage = job(app, "job-partage");
        Chain editee = chaine(app, "editee");
        Chain autre = chaine(app, "autre");
        ChainStep e1 = etape(editee, partage, "E1");
        etape(autre, partage, "A1");
        production(autre, ProductionStatus.RUNNING);

        // id + champs identiques à l'existant, sans confirmation : ni 400 (partage) ni 409 (autre chaîne en cours)
        publier(editee, 0, List.of(etapeExistante("s1", e1, "E1-renommee",
                        Map.of("id", partage.getId(), "fields", champs(app, "job-partage", "echo ok")))),
                List.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[0].jobId").value(partage.getId()));

        assertThat(stepRepository.findById(e1.getId()).orElseThrow().getName()).isEqualTo("E1-renommee");
    }

    // ---- Outils ----

    private ResultActions publier(Chain chain, long version, List<Map<String, Object>> etapes,
                                  List<Map<String, Object>> liens) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("steps", etapes);
        corps.put("dependencies", liens);
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    private static Map<String, Object> etapeNouvelle(String ref, String nom, Map<String, Object> job) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", ref);
        e.put("name", nom);
        e.put("job", job);
        return e;
    }

    private static Map<String, Object> etapeExistante(String ref, ChainStep step, String nom, Map<String, Object> job) {
        Map<String, Object> e = etapeNouvelle(ref, nom, job);
        e.put("id", step.getId());
        return e;
    }

    private static Map<String, Object> jobParId(Job job) {
        return Map.of("id", job.getId());
    }

    /** Champs d'un job SHELL tels que les envoie l'éditeur (mêmes valeurs par défaut que {@link #job}). */
    private static Map<String, Object> champs(Environment app, String nom, String payload) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", nom);
        f.put("type", "SHELL");
        f.put("taskPayload", payload);
        return f;
    }

    private static Map<String, Object> lien(String from, String to, String condition) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("fromRef", from);
        l.put("toRef", to);
        l.put("condition", condition);
        return l;
    }

    private JsonNode lire(String s) {
        try {
            return json.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Long> idsParRef(JsonNode reponse) {
        Map<String, Long> ids = new LinkedHashMap<>();
        reponse.get("steps").forEach(s -> ids.put(s.get("ref").asText(), s.get("id").isNull() ? null : s.get("id").asLong()));
        return ids;
    }

    /** Liens de la chaîne (y compris ceux des étapes retirées) : « prérequis>étape:condition ». */
    private List<String> liens(Chain chain) {
        return dependencyRepository.findByStepChainId(chain.getId()).stream()
                .map(d -> d.getDependsOnStep().getId() + ">" + d.getStep().getId() + ":" + d.getCondition())
                .toList();
    }

    /** Photographie lisible de tout ce qu'une publication peut toucher, pour comparer avant/après. */
    private String etatDeLaBase(Chain chain, Environment app) {
        List<String> lignes = new ArrayList<>();
        lignes.add("version=" + version(chain));
        stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId()).stream()
                .sorted(java.util.Comparator.comparing(ChainStep::getId))
                .forEach(s -> lignes.add("step " + s.getId() + " " + s.getName() + " job=" + s.getJob().getId()
                        + " ordre=" + s.getOrderHint() + " retiree=" + s.isRetired()));
        dependencyRepository.findByStepChainId(chain.getId()).stream()
                .sorted(java.util.Comparator.comparing(ChainDependency::getId))
                .forEach(d -> lignes.add("dep " + d.getId() + " " + d.getDependsOnStep().getId() + ">"
                        + d.getStep().getId() + " " + d.getCondition()));
        JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId())
                .forEach(j -> lignes.add("job " + j.getId() + " " + j.getName() + " " + j.getType() + " "
                        + j.getTaskPayload() + " " + j.getTimeoutSeconds() + " " + j.getRetryCount() + " "
                        + j.getRetryDelaySeconds() + " " + j.getEnabled()));
        return String.join("\n", lignes);
    }

    private long version(Chain chain) {
        return chainRepository.findById(chain.getId()).orElseThrow().getVersion();
    }

    private Environment application(String code) {
        Environment app = new Environment();
        app.setCode(code);
        return environmentRepository.save(app);
    }

    private Chain chaine(Environment app, String nom) {
        return JobsDeTest.chaineNommee(chainRepository, app, nom);
    }

    /** Job créé directement dans la chaîne donnée. */
    private Job jobDe(Chain chain, String nom) {
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobRepository.save(job);
    }

    private Job job(Environment app, String nom) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        return jobRepository.save(job);
    }

    private ChainStep etape(Chain chain, Job job, String nom) {
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(nom);
        return stepRepository.save(step);
    }

    /** {@code step} dépend de {@code prerequis}. */
    private ChainDependency dependance(ChainStep step, ChainStep prerequis, DependencyCondition condition) {
        ChainDependency dep = new ChainDependency();
        dep.setStep(step);
        dep.setDependsOnStep(prerequis);
        dep.setCondition(condition);
        return dependencyRepository.save(dep);
    }

    private Production production(Chain chain, ProductionStatus statut) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(statut);
        return productionRepository.save(prod);
    }

    /** Une production terminée avec un run sur chacune des étapes données (historique d'exécution). */
    private void historique(Chain chain, ChainStep... etapes) {
        Production prod = production(chain, ProductionStatus.DONE_OK);
        for (ChainStep step : etapes) {
            Run run = new Run();
            run.setProduction(prod);
            run.setChainStep(step);
            run.setJob(step.getJob());
            run.setStatus(RunStatus.DONE_OK);
            run.setAttempt(1);
            runRepository.save(run);
        }
    }
}
