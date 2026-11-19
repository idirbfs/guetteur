package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Outils communs des tests des versions de conception : jeu de données, publication par
 * {@code PUT /chains/{id}/design} (le vrai chemin, qui écrit instantané et audit) et lecture JSON.
 */
@SpringBootTest
@AutoConfigureMockMvc
abstract class AbstractVersionsTest {

    private static final AtomicInteger COMPTEUR = new AtomicInteger();

    @Autowired protected MockMvc mvc;
    @Autowired protected org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired protected ObjectMapper json;
    @Autowired protected ApplicationRepository applicationRepository;
    @Autowired protected ChainRepository chainRepository;
    @Autowired protected JobRepository jobRepository;
    @Autowired protected ChainStepRepository stepRepository;
    @Autowired protected ChainDependencyRepository dependencyRepository;
    @Autowired protected ChainVersionRepository versionRepository;
    @Autowired protected AuditLogRepository auditLogRepository;
    @Autowired protected ProductionRepository productionRepository;
    @Autowired protected RunRepository runRepository;
    @Autowired protected VariableRepository variableRepository;
    @Autowired protected JobTriggerRepository triggerRepository;
    @Autowired protected AlertRuleRepository alertRuleRepository;
    @Autowired protected TransactionTemplate transactions;

    // ---- Jeu de données ----

    protected Application application(String prefixe) {
        Application app = new Application();
        app.setCode(prefixe + "-" + COMPTEUR.incrementAndGet());
        app.setName(app.getCode());
        return applicationRepository.save(app);
    }

    protected Chain chaine(Application app, String nom) {
        return JobsDeTest.chaineNommee(chainRepository, app, nom);
    }

    /** Job créé directement dans la chaîne donnée. */
    protected Job jobDe(Chain chain, String nom, String payload, int timeout) {
        Job job = new Job();
        job.setChainId(chain.getId());
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload(payload);
        job.setTimeoutSeconds(timeout);
        return jobRepository.save(job);
    }

    protected Job job(Application app, String nom, String payload, int timeout) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName(nom);
        job.setType(JobType.SHELL);
        job.setTaskPayload(payload);
        job.setTimeoutSeconds(timeout);
        return jobRepository.save(job);
    }

    protected Job job(Application app, String nom) {
        return job(app, nom, "echo ok", 60);
    }

    protected Variable variable(Chain chain, String nom, String valeur, boolean secret) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(chain.getId());
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secret);
        return variableRepository.save(v);
    }

    /** Une production terminée avec un run sur chacune des étapes données (historique d'exécution). */
    protected Production historique(Chain chain, ProductionStatus statut, ChainStep... etapes) {
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now().minusDays(COMPTEUR.incrementAndGet()));
        prod.setStatus(statut);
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
        return prod;
    }

    /** Incrément de version sans instantané, comme les écrans hérités (étapes, liens, déclencheurs…). */
    protected void bumpHerite(Chain chain) {
        transactions.executeWithoutResult(t -> chainRepository.bumpVersion(chain.getId()));
    }

    protected List<ChainStep> etapesActives(Chain chain) {
        return stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId());
    }

    protected List<AuditLog> audits(Chain chain, String action) {
        return auditLogRepository.findAll().stream()
                .filter(l -> ("chain " + chain.getId()).equals(l.getTarget()) && action.equals(l.getAction()))
                .toList();
    }

    // ---- Corps de publication ----

    protected static Map<String, Object> etape(String ref, Long id, String nom, Map<String, Object> job) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", ref);
        if (id != null) {
            e.put("id", id);
        }
        e.put("name", nom);
        e.put("job", job);
        return e;
    }

    protected static Map<String, Object> jobParId(Job job) {
        return Map.of("id", job.getId());
    }

    protected static Map<String, Object> jobNeuf(Application app, String nom, String payload, int timeout) {
        return Map.of("fields", champsDeJob(app, nom, payload, timeout));
    }

    protected static Map<String, Object> jobModifie(Job job, Application app, String nom, String payload,
                                                    int timeout) {
        return Map.of("id", job.getId(), "fields", champsDeJob(app, nom, payload, timeout));
    }

    protected static Map<String, Object> champsDeJob(Application app, String nom, String payload, int timeout) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("applicationId", app.getId());
        f.put("name", nom);
        f.put("type", "SHELL");
        f.put("taskPayload", payload);
        f.put("timeoutSeconds", timeout);
        return f;
    }

    protected static Map<String, Object> lien(String from, String to, String condition) {
        Map<String, Object> l = new LinkedHashMap<>();
        l.put("fromRef", from);
        l.put("toRef", to);
        l.put("condition", condition);
        return l;
    }

    protected static Map<String, Object> corps(long version, String commentaire, List<Map<String, Object>> etapes,
                                               List<Map<String, Object>> liens) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("version", version);
        c.put("comment", commentaire);
        c.put("steps", etapes);
        c.put("dependencies", liens);
        return c;
    }

    protected static Map<String, Object> declencheurCron(Chain chain, Long id, String cron) {
        Map<String, Object> champs = new LinkedHashMap<>();
        champs.put("targetId", chain.getId());
        champs.put("scheduleType", "CRON");
        champs.put("cronExpression", cron);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", id);
        d.put("fields", champs);
        return d;
    }

    protected static Map<String, Object> variableVoulue(Long id, String nom, String valeur, boolean secret) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", id);
        v.put("name", nom);
        v.put("value", valeur);
        v.put("secret", secret);
        return v;
    }

    protected static Map<String, Object> alerte(boolean echec, boolean depassement, String facteur, String webhook) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("onFailure", echec);
        a.put("onOverrun", depassement);
        a.put("overrunFactor", facteur == null ? null : new java.math.BigDecimal(facteur));
        a.put("webhookUrl", webhook);
        return a;
    }

    // ---- Appels ----

    protected ResultActions publier(Chain chain, Map<String, Object> corps) throws Exception {
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    /** Publie et exige 200 ; renvoie la nouvelle version de la chaîne. */
    protected long publierOk(Chain chain, Map<String, Object> corps) throws Exception {
        String reponse = publier(chain, corps).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
        return json.readTree(reponse).get("version").asLong();
    }

    protected ResultActions restaurer(Chain chain, long numero, Map<String, Object> corps) throws Exception {
        return mvc.perform(post("/api/v1/chains/" + chain.getId() + "/versions/" + numero + "/restore")
                .header("X-Operator", "bob")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    protected ResultActions lire(String url) throws Exception {
        return mvc.perform(get(url));
    }

    protected JsonNode lireOk(String url) throws Exception {
        return json.readTree(lire(url).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    protected JsonNode arbre(String s) {
        try {
            return json.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected static List<String> textes(JsonNode tableau) {
        List<String> textes = new ArrayList<>();
        tableau.forEach(n -> textes.add(n.asText()));
        return textes;
    }

    protected static String versions(Chain chain) {
        return "/api/v1/chains/" + chain.getId() + "/versions";
    }

    /** Publie une première version à trois étapes A, B, C (B après A, C après B) ; renvoie les étapes actives. */
    protected List<ChainStep> publierABC(Chain chain, Job job) throws Exception {
        publierOk(chain, corps(chainRepository.currentVersion(chain.getId()), "initiale", List.of(
                        etape("a", null, "A", jobParId(job)),
                        etape("b", null, "B", jobParId(job)),
                        etape("c", null, "C", jobParId(job))),
                List.of(lien("a", "b", "ON_SUCCESS"), lien("b", "c", "ON_SUCCESS"))));
        return etapesActives(chain);
    }
}
