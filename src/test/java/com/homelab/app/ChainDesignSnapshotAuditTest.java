package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.ChainSnapshotService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Publication d'une conception : un instantané immuable ({@code chain_version}) et une entrée d'audit
 * {@code PUBLISH_CHAIN_DESIGN} détaillée par publication, dans la même transaction que l'application.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ChainDesignSnapshotAuditTest {

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired VariableRepository variableRepository;
    @Autowired ChainSnapshotService snapshotService;

    @Test
    void unInstantaneParPublication() throws Exception {
        Application app = application("DS-INST");
        Job job = job(app, "extraire", 60);
        Chain chain = chaine(app, "inst");

        JsonNode reponse = lire(publier(chain, 0, "première version", List.of(
                        etapeNouvelle("a", "A", jobParId(job)),
                        etapeNouvelle("b", "B", jobParId(job))),
                List.of(lien("a", "b", "ON_FAILURE")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1))
                .andReturn().getResponse().getContentAsString());
        long idA = reponse.get("steps").get(0).get("id").asLong();
        long idB = reponse.get("steps").get(1).get("id").asLong();

        List<ChainVersion> versions = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId());
        assertThat(versions).hasSize(1);
        ChainVersion v = versions.get(0);
        assertThat(v.getNumero()).isEqualTo(1L);
        assertThat(v.getComment()).isEqualTo("première version");
        assertThat(v.getWho()).isEqualTo("alice");
        assertThat(v.getStatus()).isEqualTo("PUBLISHED");
        assertThat(v.getCreatedAt()).isNotNull();

        JsonNode inst = lire(v.getSnapshot());
        assertThat(inst.at("/chain/id").asLong()).isEqualTo(chain.getId());
        assertThat(inst.at("/chain/name").asText()).isEqualTo("inst");
        assertThat(inst.get("steps")).hasSize(2);
        assertThat(inst.at("/steps/0/id").asLong()).isEqualTo(idA);
        assertThat(inst.at("/steps/0/name").asText()).isEqualTo("A");
        assertThat(inst.at("/steps/0/jobId").asLong()).isEqualTo(job.getId());
        assertThat(inst.at("/steps/1/name").asText()).isEqualTo("B");
        assertThat(inst.get("jobs")).hasSize(1);
        JsonNode j = inst.at("/jobs/0");
        assertThat(j.get("id").asLong()).isEqualTo(job.getId());
        assertThat(j.get("name").asText()).isEqualTo("extraire");
        assertThat(j.get("type").asText()).isEqualTo("SHELL");
        assertThat(j.get("taskPayload").asText()).isEqualTo("echo ok");
        assertThat(j.get("timeoutSeconds").asInt()).isEqualTo(60);
        assertThat(j.get("retryCount").asInt()).isZero();
        assertThat(j.get("retryDelaySeconds").asInt()).isEqualTo(60);
        assertThat(inst.get("dependencies")).hasSize(1);
        assertThat(inst.at("/dependencies/0/stepId").asLong()).isEqualTo(idB);
        assertThat(inst.at("/dependencies/0/dependsOnStepId").asLong()).isEqualTo(idA);
        assertThat(inst.at("/dependencies/0/condition").asText()).isEqualTo("ON_FAILURE");

        // relu après coup, l'état publié donne exactement le même instantané (ordre déterministe)
        assertThat(snapshotService.snapshot(chain.getId())).isEqualTo(v.getSnapshot());
    }

    @Test
    void lAuditListeLesChangements() throws Exception {
        Application app = application("DS-AUDIT");
        Job j1 = job(app, "j1", 60);
        Job j2 = job(app, "j2", 60);
        Chain chain = chaine(app, "audit");
        ChainStep a = etape(chain, j1, "A");
        ChainStep b = etape(chain, j1, "B");

        // trois changements : timeout de j1 (60 → 120), nouvelle étape C, nouveau lien A → B en ON_FAILURE
        Map<String, Object> j1Modifie = Map.of("id", j1.getId(), "fields", champs(app, "j1", "echo ok", 120));
        publier(chain, 0, null, List.of(
                        etapeExistante("a", a, "A", j1Modifie),
                        etapeExistante("b", b, "B", jobParId(j1)),
                        etapeNouvelle("c", "C", jobParId(j2))),
                List.of(lien("a", "b", "ON_FAILURE")))
                .andExpect(status().isOk());

        AuditLog log = auditUnique(chain);
        assertThat(log.getWho()).isEqualTo("alice");
        JsonNode details = lire(log.getDetails());
        assertThat(details.get("versionAvant").asLong()).isZero();
        assertThat(details.get("versionApres").asLong()).isEqualTo(1L);
        assertThat(textes(details.get("changes"))).containsExactly(
                "job modifié : j1 (timeoutSeconds 60 → 120)",
                "étape ajoutée : C",
                "lien ajouté : A → B (ON_FAILURE)");
    }

    @Test
    void lAuditDecritRenommageConditionSuppressionEtJobs() throws Exception {
        Application app = application("DS-AUDIT2");
        Job j1 = job(app, "j1", 60);
        Job partage = job(app, "partage", 60);
        Chain autre = chaine(app, "autre-chaine");
        etape(autre, partage, "X");
        Chain chain = chaine(app, "audit2");
        ChainStep a = etape(chain, j1, "A");
        ChainStep b = etape(chain, j1, "B");
        ChainStep c = etape(chain, j1, "C");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        dependance(c, a, DependencyCondition.ON_SUCCESS);

        Map<String, Object> partageConfirme = new LinkedHashMap<>();
        partageConfirme.put("id", partage.getId());
        partageConfirme.put("fields", champs(app, "partage", "echo ok", 90));
        partageConfirme.put("confirmShared", true);
        publier(chain, 0, null, List.of(
                        etapeExistante("a", a, "A2", jobParId(j1)),
                        etapeExistante("b", b, "B", jobParId(j1)),
                        etapeNouvelle("p", "P", partageConfirme),
                        etapeNouvelle("n", "N", Map.of("fields", champs(app, "neuf", "echo neuf", 30)))),
                List.of(lien("a", "b", "ON_FAILURE")))
                .andExpect(status().isOk());

        assertThat(textes(lire(auditUnique(chain).getDetails()).get("changes"))).containsExactly(
                "étape renommée : A → A2",
                "job modifié pour toutes les chaînes : partage (timeoutSeconds 60 → 90) ; autres chaînes : autre-chaine"
                        + " (id " + autre.getId() + ")",
                "étape ajoutée : P",
                "job créé : neuf",
                "étape ajoutée : N",
                "étape supprimée : C",
                "condition modifiée : A2 → B (ON_SUCCESS → ON_FAILURE)");
    }

    @Test
    void echecNeLaisseNiInstantaneNiAudit() throws Exception {
        Application app = application("DS-ECHEC");
        Job job = job(app, "j", 60);
        Chain chain = chaine(app, "echec");

        // le dernier lien ferme un cycle : 400, rien ne doit rester
        publier(chain, 0, "ne doit pas rester", List.of(
                        etapeNouvelle("a", "A", jobParId(job)),
                        etapeNouvelle("b", "B", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS"), lien("b", "a", "ON_SUCCESS")))
                .andExpect(status().isBadRequest());

        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).isEmpty();
        assertThat(audits(chain)).isEmpty();
        assertThat(chainRepository.currentVersion(chain.getId())).isZero();
    }

    @Test
    void variableSecreteAbsenteDeLInstantane() throws Exception {
        // variable secrète existante, section variables absente : l'instantané la liste sans sa valeur
        Application app = application("DS-SECRET");
        Job job = job(app, "j", 60);
        Chain chain = chaine(app, "secret");
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(chain.getId());
        v.setName("TOKEN");
        v.setValue("SECRET-XYZ");
        v.setSecret(true);
        variableRepository.save(v);

        publier(chain, 0, null, List.of(etapeNouvelle("a", "A", jobParId(job))), List.of())
                .andExpect(status().isOk());

        ChainVersion version = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0);
        assertThat(version.getSnapshot()).doesNotContain("SECRET-XYZ");
        assertThat(snapshotService.snapshot(chain.getId())).doesNotContain("SECRET-XYZ");
        assertThat(auditUnique(chain).getDetails()).doesNotContain("SECRET-XYZ");
    }

    @Test
    void etapeRetireeAbsenteDeLInstantane() throws Exception {
        Application app = application("DS-RETIREE");
        Job job = job(app, "j", 60);
        Chain chain = chaine(app, "retiree");
        ChainStep a = etape(chain, job, "A");
        ChainStep b = etape(chain, job, "B");
        dependance(b, a, DependencyCondition.ON_SUCCESS);
        historique(chain, b);

        publier(chain, 0, null, List.of(etapeExistante("a", a, "A", jobParId(job))), List.of())
                .andExpect(status().isOk());

        assertThat(stepRepository.findById(b.getId()).orElseThrow().isRetired()).isTrue();
        JsonNode inst = lire(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0).getSnapshot());
        assertThat(inst.get("steps")).hasSize(1);
        assertThat(inst.at("/steps/0/id").asLong()).isEqualTo(a.getId());
        assertThat(inst.get("dependencies")).isEmpty();
        assertThat(textes(lire(auditUnique(chain).getDetails()).get("changes")))
                .containsExactly("étape retirée : B");
    }

    @Test
    void taskPayloadJamaisEnClairDansLAudit() throws Exception {
        Application app = application("DS-PAYLOAD");
        Job job = job(app, "appel", 60);
        job.setTaskPayload("curl -H 'Authorization: Bearer SECRET000' https://exemple");
        jobRepository.save(job);
        Chain chain = chaine(app, "payload");
        ChainStep a = etape(chain, job, "A");

        Map<String, Object> modifie = Map.of("id", job.getId(), "fields",
                champs(app, "appel", "curl -H 'Authorization: Bearer SECRET123' https://exemple", 60));
        publier(chain, 0, null, List.of(etapeExistante("a", a, "A", modifie)), List.of())
                .andExpect(status().isOk());

        String details = auditUnique(chain).getDetails();
        assertThat(details).contains("taskPayload modifié")
                .doesNotContain("SECRET123").doesNotContain("SECRET000").doesNotContain("Bearer");
        assertThat(textes(lire(details).get("changes"))).containsExactly("job modifié : appel (taskPayload modifié)");
    }

    @Test
    void commentaireTropLongRefuse400() throws Exception {
        Application app = application("DS-COMMENT");
        Job job = job(app, "j", 60);
        Chain chain = chaine(app, "comment");

        publier(chain, 0, "x".repeat(501), List.of(etapeNouvelle("a", "A", jobParId(job))), List.of())
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("comment"));
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).isEmpty();
        assertThat(audits(chain)).isEmpty();
        assertThat(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId())).isEmpty();
        assertThat(chainRepository.currentVersion(chain.getId())).isZero();

        // 500 caractères : la limite de la colonne est acceptée
        publier(chain, 0, "x".repeat(500), List.of(etapeNouvelle("a", "A", jobParId(job))), List.of())
                .andExpect(status().isOk());
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0).getComment())
                .hasSize(500);
    }

    @Test
    void publicationSansChangementEnregistreQuandMemeUneVersion() throws Exception {
        Application app = application("DS-NEUTRE");
        Job job = job(app, "j", 60);
        Chain chain = chaine(app, "neutre");
        ChainStep a = etape(chain, job, "A");

        publier(chain, 0, null, List.of(etapeExistante("a", a, "A", jobParId(job))), List.of())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1));

        List<ChainVersion> versions = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId());
        assertThat(versions).extracting(ChainVersion::getNumero).containsExactly(1L);
        assertThat(versions.get(0).getComment()).isNull();
        JsonNode details = lire(auditUnique(chain).getDetails());
        assertThat(details.get("versionAvant").asLong()).isZero();
        assertThat(details.get("versionApres").asLong()).isEqualTo(1L);
        assertThat(details.get("changes").isArray()).isTrue();
        assertThat(details.get("changes")).isEmpty();
    }

    @Test
    void deuxPublicationsDonnentDeuxInstantanes() throws Exception {
        Application app = application("DS-DEUX");
        Job job = job(app, "j", 60);
        Chain chain = chaine(app, "deux");

        publier(chain, 0, "v1", List.of(etapeNouvelle("a", "A", jobParId(job))), List.of())
                .andExpect(status().isOk());
        ChainStep a = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()).get(0);
        publier(chain, 1, "v2", List.of(
                        etapeExistante("a", a, "A", jobParId(job)),
                        etapeNouvelle("b", "B", jobParId(job))),
                List.of(lien("a", "b", "ALWAYS")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2));

        List<ChainVersion> versions = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId());
        assertThat(versions).extracting(ChainVersion::getNumero).containsExactly(2L, 1L);
        assertThat(versions).extracting(ChainVersion::getComment).containsExactly("v2", "v1");
        assertThat(lire(versions.get(1).getSnapshot()).get("steps")).hasSize(1);
        assertThat(lire(versions.get(0).getSnapshot()).get("steps")).hasSize(2);
        assertThat(audits(chain)).hasSize(2)
                .extracting(l -> lire(l.getDetails()).get("versionApres").asLong())
                .containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    void uniciteChaineNumeroEstGarantie() {
        Application app = application("DS-UNIQUE");
        Chain chain = chaine(app, "unique");
        versionRepository.saveAndFlush(new ChainVersion(chain.getId(), 1L, "{}", "alice", null, "PUBLISHED",
                Instant.now()));

        assertThatThrownBy(() -> versionRepository.saveAndFlush(new ChainVersion(chain.getId(), 1L, "{}", "bob",
                null, "PUBLISHED", Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(versionRepository.findByChainIdOrderByNumeroDesc(chain.getId())).hasSize(1);
    }

    // ---- Outils ----

    private ResultActions publier(Chain chain, long version, String commentaire, List<Map<String, Object>> etapes,
                                  List<Map<String, Object>> liens) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("comment", commentaire);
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

    private static Map<String, Object> champs(Application app, String nom, String payload, int timeout) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("applicationId", app.getId());
        f.put("name", nom);
        f.put("type", "SHELL");
        f.put("taskPayload", payload);
        f.put("timeoutSeconds", timeout);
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

    private static List<String> textes(JsonNode tableau) {
        List<String> textes = new ArrayList<>();
        tableau.forEach(n -> textes.add(n.asText()));
        return textes;
    }

    private List<AuditLog> audits(Chain chain) {
        return auditLogRepository.findAll().stream()
                .filter(l -> ("chain " + chain.getId()).equals(l.getTarget()))
                .toList();
    }

    private AuditLog auditUnique(Chain chain) {
        List<AuditLog> logs = audits(chain);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getAction()).isEqualTo("PUBLISH_CHAIN_DESIGN");
        return logs.get(0);
    }

    private Application application(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        return applicationRepository.save(app);
    }

    private Chain chaine(Application app, String nom) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(nom);
        return chainRepository.save(chain);
    }

    private Job job(Application app, String nom, int timeout) {
        Job job = new Job();
        job.setApplication(app);
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload("echo ok");
        job.setTimeoutSeconds(timeout);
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

    /** Une production terminée avec un run sur chacune des étapes données (historique d'exécution). */
    private void historique(Chain chain, ChainStep... etapes) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.DONE_OK);
        prod = productionRepository.save(prod);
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
