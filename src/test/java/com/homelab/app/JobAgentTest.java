package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.agent.Jetons;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Jobs de type {@code AGENT} : API des jobs (agent obligatoire, script absolu), publication de conception
 * (validation, audit par nom d'agent, copie), instantané (nom de l'agent, jamais le jeton ni son empreinte) et
 * retour arrière.
 */
@SpringBootTest
@AutoConfigureMockMvc
class JobAgentTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final String SCRIPT = "{\"script\":\"/opt/scripts/sauvegarde.sh\",\"args\":[\"--complet\",\"x\"]}";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AgentRepository agentRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository stepRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ChainVersionRepository versionRepository;
    @Autowired AuditLogRepository auditLogRepository;

    // ---- API des jobs ----

    @Test
    void creerUnJobAgentAvecScript() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");

        String reponse = mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "sauvegarde", "AGENT", SCRIPT, agent.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.type").value("AGENT"))
                .andExpect(jsonPath("$.agentId").value(agent.getId()))
                .andReturn().getResponse().getContentAsString();
        // l'entité Agent n'est jamais sérialisée : ni objet « agent », ni empreinte du jeton
        assertThat(json.readTree(reponse).has("agent")).isFalse();
        assertThat(reponse).doesNotContain(agent.getJetonEmpreinte()).doesNotContain("jetonEmpreinte");

        long id = json.readTree(reponse).get("id").asLong();
        String relu = mvc.perform(get("/api/v1/jobs/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(agent.getId()))
                .andReturn().getResponse().getContentAsString();
        assertThat(relu).doesNotContain(agent.getJetonEmpreinte());
        assertThat(jobRepository.findById(id).orElseThrow().getAgentId()).isEqualTo(agent.getId());
    }

    @Test
    void jobAgentSansAgentRefuse400() throws Exception {
        Environment app = application();
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "sans-agent", "AGENT", SCRIPT, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("agent")));
    }

    @Test
    void jobAgentAvecAgentInexistantRefuse400() throws Exception {
        Environment app = application();
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "agent-fantome", "AGENT", SCRIPT, 987_654_321L)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("introuvable")));
    }

    @Test
    void scriptRelatifRefuse400() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "relatif", "AGENT", "{\"script\":\"scripts/x.sh\"}", agent.getId())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("absolu")));
    }

    @Test
    void scriptWindowsAvecLecteurAccepte() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-windows");
        for (String script : new String[]{"C:\\\\ProgramData\\\\App0000Agent\\\\scripts\\\\x.cmd",
                "D:/scripts/x.ps1"}) {
            mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                            .content(corpsJob(app, "win-" + script.charAt(0), "AGENT",
                                    "{\"script\":\"" + script + "\"}", agent.getId())))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void scriptWindowsSansLecteurOuReseauRefuse400() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-windows-ko");
        for (String script : new String[]{"C:x.cmd", "C:\\\\", "\\\\\\\\serveur\\\\partage\\\\x.cmd",
                "scripts\\\\x.cmd", "1:/x.cmd"}) {
            mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                            .content(corpsJob(app, "win-ko", "AGENT", "{\"script\":\"" + script + "\"}",
                                    agent.getId())))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("absolu")));
        }
    }

    @Test
    void payloadAgentInvalideRefuse400() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        for (String payload : List.of(
                "", "pas du json", "[\"/x.sh\"]", "{}", "{\"script\":\"\"}", "{\"script\":42}",
                "{\"script\":\"/x.sh\",\"args\":\"seul\"}", "{\"script\":\"/x.sh\",\"args\":[\"a\",7]}",
                "{\"script\":\"/x.sh\",\"args\":[null]}")) {
            mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                            .content(corpsJob(app, "mauvais", "AGENT", payload, agent.getId())))
                    .andExpect(status().isBadRequest());
        }
        // args absent ou vide : valide
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "sans-args", "AGENT", "{\"script\":\"/x.sh\"}", agent.getId())))
                .andExpect(status().isOk());
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "args-vides", "AGENT", "{\"script\":\"/x.sh\",\"args\":[]}",
                                agent.getId())))
                .andExpect(status().isOk());
    }

    @Test
    void agentSurUnJobShellRefuse400() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "shell-avec-agent", "SHELL", "echo ok", agent.getId())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("agent")));
    }

    @Test
    void modifierUnJobChangeEtEffaceLAgent() throws Exception {
        Environment app = application();
        Agent a1 = agent("srv-test");
        Agent a2 = agent("srv-autre");
        long id = json.readTree(mvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "bascule", "AGENT", SCRIPT, a1.getId())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("id").asLong();

        mvc.perform(put("/api/v1/jobs/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "bascule", "AGENT", SCRIPT, a2.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(a2.getId()));
        assertThat(jobRepository.findById(id).orElseThrow().getAgentId()).isEqualTo(a2.getId());
        // l'audit nomme l'agent (un nom n'est pas un secret), jamais le payload
        List<AuditLog> audits = auditLogRepository.findAll().stream()
                .filter(a -> ("job " + id).equals(a.getTarget()) && "UPDATE_JOB".equals(a.getAction())).toList();
        assertThat(audits).hasSize(1);
        assertThat(audits.get(0).getDetails()).contains("agent srv-test → srv-autre").doesNotContain("sauvegarde.sh");

        // le même job passe en SHELL : l'agent est détaché
        mvc.perform(put("/api/v1/jobs/" + id).contentType(MediaType.APPLICATION_JSON)
                        .content(corpsJob(app, "bascule", "SHELL", "echo ok", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").doesNotExist());
        assertThat(jobRepository.findById(id).orElseThrow().getAgentId()).isNull();
    }

    // ---- Conception ----

    @Test
    void publicationDeConceptionAvecJobAgent() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        Chain chain = chaine(app);

        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                        champsAgent(app, "job-conception", SCRIPT, agent.getId())))))
                .andExpect(status().isOk());

        Job job = JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).stream()
                .filter(j -> j.getName().equals("job-conception")).findFirst().orElseThrow();
        assertThat(job.getType()).isEqualTo(JobType.AGENT);
        assertThat(job.getAgentId()).isEqualTo(agent.getId());
        mvc.perform(get("/api/v1/jobs/" + job.getId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentId").value(agent.getId()));
        // republier le job tel quel n'est pas une modification (agentId compris dans la comparaison)
        publier(chain, 1, List.of(etapeExistante(chain, "a", "A", Map.of("id", job.getId(), "fields",
                        champsAgent(app, "job-conception", SCRIPT, agent.getId())))))
                .andExpect(status().isOk());
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getAgentId()).isEqualTo(agent.getId());
    }

    @Test
    void conceptionRefuseUnJobAgentInvalide() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        Chain chain = chaine(app);

        // sans agent : problème sur le champ job.agentId de l'étape
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                        champsAgent(app, "sans-agent", SCRIPT, null)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("a"))
                .andExpect(jsonPath("$.problems[0].field").value("job.agentId"));
        // agent inexistant
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                        champsAgent(app, "fantome", SCRIPT, 987_654_321L)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.agentId"));
        // script relatif : problème sur le payload
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                        champsAgent(app, "relatif", "{\"script\":\"x.sh\"}", agent.getId())))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].ref").value("a"))
                .andExpect(jsonPath("$.problems[0].field").value("job.taskPayload"));
        // agent sur un job SHELL
        Map<String, Object> shell = champsAgent(app, "shell", "echo ok", agent.getId());
        shell.put("type", "SHELL");
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields", shell))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.agentId"));
        // rien n'a été écrit
        assertThat(JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId())).isEmpty();
        assertThat(chainRepository.findById(chain.getId()).orElseThrow().getVersion()).isZero();
    }

    @Test
    void changerLAgentParLaConceptionEstAuditeParNom() throws Exception {
        Environment app = application();
        Agent a1 = agent("srv-test");
        Agent a2 = agent("srv-autre");
        Chain chain = chaine(app);
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                champsAgent(app, "bascule-conception", SCRIPT, a1.getId()))))).andExpect(status().isOk());
        Job job = JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).get(0);

        publier(chain, 1, List.of(etapeExistante(chain, "a", "A", Map.of("id", job.getId(), "fields",
                champsAgent(app, "bascule-conception", SCRIPT, a2.getId()))))).andExpect(status().isOk());

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getAgentId()).isEqualTo(a2.getId());
        List<AuditLog> audits = auditLogRepository.findAll().stream()
                .filter(a -> ("chain " + chain.getId()).equals(a.getTarget())
                        && "PUBLISH_CHAIN_DESIGN".equals(a.getAction())).toList();
        assertThat(audits).hasSize(2);
        String details = audits.get(1).getDetails();
        assertThat(details).contains("agent srv-test → srv-autre").doesNotContain("sauvegarde.sh");
        assertThat(details).doesNotContain(a1.getJetonEmpreinte()).doesNotContain(a2.getJetonEmpreinte());
    }

    @Test
    void dupliquerUnJobAgentGardeLAgent() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        Job origine = new Job();
        origine.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        origine.setName("origine-agent");
        origine.setType(JobType.AGENT);
        origine.setTaskPayload(SCRIPT);
        origine.setAgent(agent);
        origine = jobRepository.save(origine);
        Chain chain = chaine(app);

        Map<String, Object> champs = champsAgent(app, "origine-agent", "{\"script\":\"/opt/scripts/autre.sh\"}",
                agent.getId());
        publier(chain, 0, List.of(etapeNouvelle("a", "A",
                Map.of("id", origine.getId(), "fields", champs, "duplicate", true)))).andExpect(status().isOk());

        Job copie = JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).stream()
                .filter(j -> j.getName().startsWith("origine-agent (copie")).findFirst().orElseThrow();
        assertThat(copie.getType()).isEqualTo(JobType.AGENT);
        assertThat(copie.getAgentId()).isEqualTo(agent.getId());
    }

    // ---- Instantané ----

    @Test
    void linstantaneContientLeNomDeLAgentSansJeton() throws Exception {
        Environment app = application();
        Agent agent = agent("srv-test");
        Chain chain = chaine(app);
        Map<String, Object> shell = champsAgent(app, "job-shell", "echo ok", null);
        shell.put("type", "SHELL");
        publier(chain, 0, List.of(
                etapeNouvelle("a", "A", Map.of("fields", champsAgent(app, "job-agent", SCRIPT, agent.getId()))),
                etapeNouvelle("b", "B", Map.of("fields", shell)))).andExpect(status().isOk());

        ChainVersion v = versionRepository.findByChainIdOrderByNumeroDesc(chain.getId()).get(0);
        String instantane = v.getSnapshot();
        assertThat(instantane).contains("\"agent\":\"srv-test\"");
        assertThat(instantane).doesNotContain(agent.getJetonEmpreinte()).doesNotContain("jeton");
        JsonNode jobs = json.readTree(instantane).get("jobs");
        assertThat(jobs).hasSize(2);
        for (JsonNode j : jobs) {
            // clé présente pour tous les jobs : nom de l'agent, ou null hors type AGENT
            assertThat(j.has("agent")).isTrue();
            assertThat(j.get("agent").isNull()).isEqualTo(!"AGENT".equals(j.get("type").asText()));
        }
    }

    // ---- Retour arrière ----

    @Test
    void restaurerUneVersionRetabliLAgent() throws Exception {
        Environment app = application();
        Agent a1 = agent("srv-test");
        Agent a2 = agent("srv-autre");
        Chain chain = chaine(app);
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                champsAgent(app, "restaure", SCRIPT, a1.getId()))))).andExpect(status().isOk());
        Job job = JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).get(0);
        publier(chain, 1, List.of(etapeExistante(chain, "a", "A", Map.of("id", job.getId(), "fields",
                champsAgent(app, "restaure", SCRIPT, a2.getId()))))).andExpect(status().isOk());
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getAgentId()).isEqualTo(a2.getId());

        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 2);
        corps.put("sharedJobs", "MODIFY");
        mvc.perform(post("/api/v1/chains/" + chain.getId() + "/versions/1/restore")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)))
                .andExpect(status().isOk());

        assertThat(jobRepository.findById(job.getId()).orElseThrow().getAgentId()).isEqualTo(a1.getId());
    }

    @Test
    void restaurerRefuseSiLAgentDeLaVersionNExistePlus() throws Exception {
        Environment app = application();
        String nomDisparu = "srv-disparu-" + SEQ.incrementAndGet();
        Agent a1 = agent(nomDisparu);
        Agent a2 = agent("srv-autre");
        Chain chain = chaine(app);
        publier(chain, 0, List.of(etapeNouvelle("a", "A", Map.of("fields",
                champsAgent(app, "orphelin", SCRIPT, a1.getId()))))).andExpect(status().isOk());
        Job job = JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).get(0);
        publier(chain, 1, List.of(etapeExistante(chain, "a", "A", Map.of("id", job.getId(), "fields",
                champsAgent(app, "orphelin", SCRIPT, a2.getId()))))).andExpect(status().isOk());
        agentRepository.delete(a1); // plus aucun job ne le vise

        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", 2);
        corps.put("sharedJobs", "MODIFY");
        mvc.perform(post("/api/v1/chains/" + chain.getId() + "/versions/1/restore")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(corps)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0].field").value("job.agentId"))
                .andExpect(jsonPath("$.problems[0].message").value(org.hamcrest.Matchers.containsString(nomDisparu)));
        assertThat(jobRepository.findById(job.getId()).orElseThrow().getAgentId()).isEqualTo(a2.getId());
    }

    // ---- Aides ----

    private Agent agent(String nom) {
        return agentRepository.findByNom(nom).orElseGet(() -> {
            Agent a = new Agent();
            a.setNom(nom);
            a.setJetonEmpreinte(Jetons.empreinte(Jetons.nouveau()));
            return agentRepository.save(a);
        });
    }

    private Environment application() {
        Environment app = new Environment();
        app.setCode("JAG" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        return environmentRepository.save(app);
    }

    private Chain chaine(Environment app) {
        return JobsDeTest.chaineNommee(chainRepository, app, "chaine-agent-" + SEQ.incrementAndGet());
    }

    private String corpsJob(Environment app, String nom, String type, String payload, Long agentId) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("chainId", JobsDeTest.chaineDe(chainRepository, app));
        m.put("name", nom);
        m.put("type", type);
        m.put("taskPayload", payload);
        if (agentId != null) {
            m.put("agentId", agentId);
        }
        return json.writeValueAsString(m);
    }

    private Map<String, Object> champsAgent(Environment app, String nom, String payload, Long agentId) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", nom);
        f.put("type", "AGENT");
        f.put("taskPayload", payload);
        if (agentId != null) {
            f.put("agentId", agentId);
        }
        return f;
    }

    private ResultActions publier(Chain chain, long version, List<Map<String, Object>> etapes) throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("version", version);
        corps.put("steps", etapes);
        corps.put("dependencies", List.of());
        return mvc.perform(put("/api/v1/chains/" + chain.getId() + "/design")
                .header("X-Operator", "alice")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(corps)));
    }

    /** L'unique étape (non retirée) de la chaîne, republiée avec son id. */
    private Map<String, Object> etapeExistante(Chain chain, String ref, String nom, Map<String, Object> job) {
        Map<String, Object> e = etapeNouvelle(ref, nom, job);
        e.put("id", stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId()).get(0).getId());
        return e;
    }

    private static Map<String, Object> etapeNouvelle(String ref, String nom, Map<String, Object> job) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("ref", ref);
        e.put("name", nom);
        e.put("job", job);
        return e;
    }
}
