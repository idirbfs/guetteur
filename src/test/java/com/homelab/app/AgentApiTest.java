package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.agent.Jetons;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des agents : création (jeton rendu une seule fois), suspension, régénération, suppression, vues. */
@SpringBootTest
@AutoConfigureMockMvc
class AgentApiTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired MockMvc mockMvc;
    @Autowired AgentRepository agentRepository;
    @Autowired AuditLogRepository auditRepository;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    private static String nom(String prefixe) {
        return prefixe + "-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
    }

    private static String corps(String nom, String description, Integer runsMax) throws Exception {
        var n = MAPPER.createObjectNode();
        n.put("nom", nom);
        if (description != null) {
            n.put("description", description);
        }
        if (runsMax != null) {
            n.put("runsMax", runsMax);
        }
        return MAPPER.writeValueAsString(n);
    }

    private JsonNode creer(String nom) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/agents").contentType("application/json")
                        .content(corps(nom, "serveur de test", 4)))
                .andExpect(status().isCreated()).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString());
    }

    private String lire(String url) throws Exception {
        return mockMvc.perform(get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static List<String> nomsDeChamps(JsonNode noeud) {
        List<String> noms = new java.util.ArrayList<>();
        noeud.fieldNames().forEachRemaining(noms::add);
        noeud.forEach(enfant -> noms.addAll(nomsDeChamps(enfant)));
        return noms;
    }

    private List<AuditLog> audit(String nom) {
        return auditRepository.findAll().stream().filter(a -> ("agent " + nom).equals(a.getTarget())).toList();
    }

    private Application application() {
        Application app = new Application();
        app.setCode("AGA" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        app.setName("App agents API");
        return applicationRepository.save(app);
    }

    private Job jobAgent(Application app, Agent agent) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("job-agent-" + SEQ.incrementAndGet());
        job.setType(JobType.AGENT);
        job.setAgent(agent);
        return jobRepository.save(job);
    }

    private Production production(Application app, int jourDeLAnnee) {
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-agent-" + SEQ.incrementAndGet());
        chain = chainRepository.save(chain);
        Production p = new Production();
        p.setChain(chain);
        p.setDateProduction(LocalDate.ofYearDay(2032, jourDeLAnnee));
        p.setStatus(ProductionStatus.RUNNING);
        return productionRepository.save(p);
    }

    private Run run(Production production, Job job, RunStatus statut, Agent fige, Instant fin) {
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(statut);
        r.setAgent(fige);
        r.setEndedAt(fin);
        return runRepository.save(r);
    }

    @Test
    void laCreationRendLeJetonUneSeuleFois() throws Exception {
        String nom = nom("srv-creation");
        MvcResult r = mockMvc.perform(post("/api/v1/agents").contentType("application/json")
                        .content(corps(nom, "serveur de sauvegarde", 7)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.agent.nom").value(nom))
                .andExpect(jsonPath("$.agent.etat").value("JAMAIS_VU"))
                .andExpect(jsonPath("$.agent.runsMax").value(7))
                .andReturn();
        JsonNode cree = MAPPER.readTree(r.getResponse().getContentAsString());
        String jeton = cree.get("jeton").asText();
        long id = cree.get("agent").get("id").asLong();
        assertThat(jeton).matches("[A-Za-z0-9_-]{43}"); // 32 octets en base64url sans remplissage

        String empreinte = Jetons.empreinte(jeton);
        assertThat(agentRepository.findById(id).orElseThrow().getJetonEmpreinte()).isEqualTo(empreinte);

        // ni la lecture unitaire, ni la liste ne contiennent le jeton ni son empreinte, ni un champ de ce nom
        // (les NOMS de champs sont vérifiés dans l'arbre : la base de test est partagée, le nom d'un autre agent peut
        // contenir le mot « empreinte »)
        for (String url : List.of("/api/v1/agents/" + id, "/api/v1/agents")) {
            String brut = lire(url);
            assertThat(brut).doesNotContain(jeton).doesNotContain(empreinte);
            assertThat(nomsDeChamps(MAPPER.readTree(brut))).noneMatch(c -> c.contains("empreinte") || c.contains("jeton"));
        }

        // l'audit CREATE_AGENT existe, vise « agent <nom> » et ne contient ni le jeton ni son empreinte
        List<AuditLog> entrees = audit(nom);
        assertThat(entrees).extracting(AuditLog::getAction).containsExactly("CREATE_AGENT");
        for (AuditLog e : entrees) {
            assertThat(e.getDetails() + e.getTarget() + e.getWho()).doesNotContain(jeton).doesNotContain(empreinte);
        }
    }

    @Test
    void lesNomsValidesEtLeMaximumParDefaut() throws Exception {
        String nom = nom("srv-defaut");
        mockMvc.perform(post("/api/v1/agents").contentType("application/json").content(corps(nom, null, null)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.agent.runsMax").value(10));
        mockMvc.perform(post("/api/v1/agents").contentType("application/json").content(corps("  ", null, 3)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/agents").contentType("application/json").content(corps("x".repeat(65), null, 3)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/agents").contentType("application/json").content(corps("a\nb", null, 3)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/agents").contentType("application/json").content(corps(nom("srv-zero"), null, 0)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void nomEnDoubleRefuse409() throws Exception {
        String nom = nom("srv-double");
        creer(nom);
        mockMvc.perform(post("/api/v1/agents").contentType("application/json").content(corps(nom, null, 3)))
                .andExpect(status().isConflict());
        assertThat(agentRepository.findAll().stream().filter(a -> nom.equals(a.getNom()))).hasSize(1);
    }

    @Test
    void suppressionDUnAgentReferenceParUnJobRefusee409() throws Exception {
        String nom = nom("srv-reference");
        long id = creer(nom).get("agent").get("id").asLong();
        Job job = jobAgent(application(), agentRepository.findById(id).orElseThrow());

        mockMvc.perform(delete("/api/v1/agents/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(job.getName())));
        assertThat(agentRepository.existsById(id)).isTrue();
        assertThat(audit(nom)).extracting(AuditLog::getAction).doesNotContain("DELETE_AGENT");

        jobRepository.delete(job);
        mockMvc.perform(delete("/api/v1/agents/" + id)).andExpect(status().isNoContent());
        assertThat(agentRepository.existsById(id)).isFalse();
        assertThat(audit(nom)).extracting(AuditLog::getAction).contains("DELETE_AGENT");
        mockMvc.perform(get("/api/v1/agents/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void suppressionDUnAgentAvecDesRunsDansSonHistoriqueRefusee409() throws Exception {
        long id = creer(nom("srv-historique")).get("agent").get("id").asLong();
        Agent agent = agentRepository.findById(id).orElseThrow();
        Application app = application();
        // le job a été supprimé ou réaffecté depuis : seul le run garde la trace de l'agent
        Job autre = jobAgent(app, null);
        run(production(app, 5), autre, RunStatus.DONE_OK, agent, Instant.now());

        mockMvc.perform(delete("/api/v1/agents/" + id)).andExpect(status().isConflict());
        assertThat(agentRepository.existsById(id)).isTrue();
    }

    @Test
    void regenererChangeLEmpreinte() throws Exception {
        String nom = nom("srv-regen");
        JsonNode cree = creer(nom);
        long id = cree.get("agent").get("id").asLong();
        String ancien = cree.get("jeton").asText();
        String ancienneEmpreinte = agentRepository.findById(id).orElseThrow().getJetonEmpreinte();

        MvcResult r = mockMvc.perform(post("/api/v1/agents/" + id + "/jeton"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                .andExpect(jsonPath("$.agent.id").value(id)).andReturn();
        String nouveau = MAPPER.readTree(r.getResponse().getContentAsString()).get("jeton").asText();

        assertThat(nouveau).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(ancien);
        String nouvelleEmpreinte = agentRepository.findById(id).orElseThrow().getJetonEmpreinte();
        assertThat(nouvelleEmpreinte).isNotEqualTo(ancienneEmpreinte).isEqualTo(Jetons.empreinte(nouveau));
        assertThat(agentRepository.findByJetonEmpreinte(ancienneEmpreinte)).isEmpty();
        assertThat(agentRepository.findByJetonEmpreinte(nouvelleEmpreinte)).isPresent();

        // l'audit trace la régénération, sans jeton ni empreinte, et la lecture ne rend jamais le nouveau jeton
        List<AuditLog> entrees = audit(nom);
        assertThat(entrees).extracting(AuditLog::getAction).containsExactly("CREATE_AGENT", "REGENERATE_AGENT_TOKEN");
        for (AuditLog e : entrees) {
            assertThat(e.getDetails() + e.getTarget() + e.getWho())
                    .doesNotContain(ancien).doesNotContain(nouveau)
                    .doesNotContain(ancienneEmpreinte).doesNotContain(nouvelleEmpreinte);
        }
        assertThat(lire("/api/v1/agents/" + id)).doesNotContain(nouveau).doesNotContain(nouvelleEmpreinte);
    }

    @Test
    void suspendreEtReprendreSontAudites() throws Exception {
        String nom = nom("srv-suspension");
        long id = creer(nom).get("agent").get("id").asLong();

        mockMvc.perform(post("/api/v1/agents/" + id + "/suspendre").header("X-Operator", "alice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.suspendu").value(true))
                .andExpect(jsonPath("$.etat").value("JAMAIS_VU"));
        assertThat(agentRepository.findById(id).orElseThrow().isSuspendu()).isTrue();

        mockMvc.perform(post("/api/v1/agents/" + id + "/reprendre").header("X-Operator", "bob"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.suspendu").value(false));
        assertThat(agentRepository.findById(id).orElseThrow().isSuspendu()).isFalse();

        List<AuditLog> entrees = audit(nom);
        assertThat(entrees).extracting(AuditLog::getAction)
                .containsExactly("CREATE_AGENT", "SUSPEND_AGENT", "RESUME_AGENT");
        assertThat(entrees).extracting(AuditLog::getTarget).containsOnly("agent " + nom);
        assertThat(entrees.get(1).getWho()).isEqualTo("alice");
        assertThat(entrees.get(2).getWho()).isEqualTo("bob");
    }

    @Test
    void suspendreUnAgentDejaSuspenduNeTracePasDeDoublon() throws Exception {
        String nom = nom("srv-idempotent");
        long id = creer(nom).get("agent").get("id").asLong();
        mockMvc.perform(post("/api/v1/agents/" + id + "/suspendre")).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/agents/" + id + "/suspendre")).andExpect(status().isOk())
                .andExpect(jsonPath("$.suspendu").value(true));
        mockMvc.perform(post("/api/v1/agents/" + id + "/reprendre")).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/agents/" + id + "/reprendre")).andExpect(status().isOk());
        assertThat(audit(nom)).extracting(AuditLog::getAction)
                .containsExactly("CREATE_AGENT", "SUSPEND_AGENT", "RESUME_AGENT");
    }

    @Test
    void modifierChangeLaDescriptionEtLeMaximum() throws Exception {
        String nom = nom("srv-modif");
        long id = creer(nom).get("agent").get("id").asLong();

        mockMvc.perform(put("/api/v1/agents/" + id).contentType("application/json")
                        .content("{\"description\":\"nouvelle description\",\"runsMax\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.description").value("nouvelle description"))
                .andExpect(jsonPath("$.runsMax").value(12))
                .andExpect(jsonPath("$.nom").value(nom));
        Agent relu = agentRepository.findById(id).orElseThrow();
        assertThat(relu.getDescription()).isEqualTo("nouvelle description");
        assertThat(relu.getRunsMax()).isEqualTo(12);

        // runsMax absent : inchangé
        mockMvc.perform(put("/api/v1/agents/" + id).contentType("application/json").content("{\"description\":\"d2\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.runsMax").value(12));
        mockMvc.perform(put("/api/v1/agents/" + id).contentType("application/json")
                        .content("{\"description\":\"d3\",\"runsMax\":0}"))
                .andExpect(status().isBadRequest());

        List<AuditLog> entrees = audit(nom);
        assertThat(entrees).extracting(AuditLog::getAction)
                .containsExactly("CREATE_AGENT", "UPDATE_AGENT", "UPDATE_AGENT");
        assertThat(entrees.get(1).getDetails()).contains("description").contains("runsMax");
        assertThat(entrees.get(1).getDetails()).doesNotContain("nouvelle description");
    }

    @Test
    void agentInconnu404() throws Exception {
        long absent = Long.MAX_VALUE - 7;
        mockMvc.perform(get("/api/v1/agents/" + absent)).andExpect(status().isNotFound());
        mockMvc.perform(put("/api/v1/agents/" + absent).contentType("application/json").content("{\"runsMax\":2}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/agents/" + absent + "/suspendre")).andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/agents/" + absent + "/reprendre")).andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/agents/" + absent + "/jeton")).andExpect(status().isNotFound());
        mockMvc.perform(delete("/api/v1/agents/" + absent)).andExpect(status().isNotFound());
    }

    @Test
    void routesSousLesDeuxPrefixes() throws Exception {
        String nom = nom("srv-prefixes");
        MvcResult r = mockMvc.perform(post("/api/agents").contentType("application/json").content(corps(nom, null, 2)))
                .andExpect(status().isCreated()).andReturn();
        long id = MAPPER.readTree(r.getResponse().getContentAsString()).get("agent").get("id").asLong();

        for (String prefixe : List.of("/api/v1/agents", "/api/agents")) {
            mockMvc.perform(get(prefixe)).andExpect(status().isOk());
            mockMvc.perform(get(prefixe + "/" + id)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.agent.nom").value(nom));
            mockMvc.perform(post(prefixe + "/" + id + "/suspendre")).andExpect(status().isOk());
            mockMvc.perform(post(prefixe + "/" + id + "/reprendre")).andExpect(status().isOk());
            mockMvc.perform(put(prefixe + "/" + id).contentType("application/json").content("{\"runsMax\":3}"))
                    .andExpect(status().isOk());
            mockMvc.perform(post(prefixe + "/" + id + "/jeton")).andExpect(status().isOk());
        }
        mockMvc.perform(delete("/api/agents/" + id)).andExpect(status().isNoContent());
    }

    @Test
    void laListeEtLeDetailCompteLesRunsEnCoursEnAttenteEtRecents() throws Exception {
        String nom = nom("srv-runs");
        long id = creer(nom).get("agent").get("id").asLong();
        Agent agent = agentRepository.findById(id).orElseThrow();
        Application app = application();
        Job job = jobAgent(app, agent);
        Instant t0 = Instant.parse("2032-03-01T10:00:00Z");

        // 1 RUNNING (figé sur l'agent), 2 PENDING (le job vise l'agent), 22 terminés
        Run enCours = run(production(app, 10), job, RunStatus.RUNNING, agent, null);
        run(production(app, 11), job, RunStatus.PENDING, null, null);
        run(production(app, 12), job, RunStatus.PENDING, null, null);
        Run plusAncien = null;
        Run plusRecent = null;
        for (int i = 0; i < 22; i++) {
            Run r = run(production(app, 20 + i), job, i % 2 == 0 ? RunStatus.DONE_OK : RunStatus.DONE_KO, agent,
                    t0.plusSeconds(i * 60L));
            if (i == 0) {
                plusAncien = r;
            }
            if (i == 21) {
                plusRecent = r;
            }
        }
        // un run d'un autre agent ne compte pas
        Agent autre = agentRepository.findById(creer(nom("srv-autre")).get("agent").get("id").asLong()).orElseThrow();
        run(production(app, 60), jobAgent(app, autre), RunStatus.RUNNING, autre, null);

        MvcResult liste = mockMvc.perform(get("/api/v1/agents")).andExpect(status().isOk()).andReturn();
        JsonNode vue = null;
        for (JsonNode n : MAPPER.readTree(liste.getResponse().getContentAsString())) {
            if (n.get("id").asLong() == id) {
                vue = n;
            }
        }
        assertThat(vue).isNotNull();
        assertThat(vue.get("runsEnCours").asLong()).isEqualTo(1);
        assertThat(vue.get("runsEnAttente").asLong()).isEqualTo(2);
        assertThat(vue.get("runsMax").asInt()).isEqualTo(4);
        assertThat(vue.get("enLigne").asBoolean()).isFalse();
        assertThat(vue.get("etat").asText()).isEqualTo("JAMAIS_VU");
        assertThat(vue.fieldNames()).toIterable().contains("id", "nom", "description", "etat", "suspendu", "enLigne",
                "version", "protocole", "hote", "os", "java", "dernierContact", "connecteDepuis", "runsEnCours",
                "runsMax", "runsEnAttente");

        MvcResult detail = mockMvc.perform(get("/api/v1/agents/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.agent.runsEnCours").value(1))
                .andExpect(jsonPath("$.agent.runsEnAttente").value(2))
                .andReturn();
        JsonNode d = MAPPER.readTree(detail.getResponse().getContentAsString());
        assertThat(d.get("runsActifs")).hasSize(3); // 1 RUNNING + 2 PENDING
        assertThat(d.get("runsActifs").get(0).get("id").asLong()).isEqualTo(enCours.getId());
        assertThat(d.get("runsActifs").get(0).get("status").asText()).isEqualTo("RUNNING");
        assertThat(d.get("runsRecents")).hasSize(20); // les 20 derniers terminés, du plus récent au plus ancien
        assertThat(d.get("runsRecents").get(0).get("id").asLong()).isEqualTo(plusRecent.getId());
        for (JsonNode r : d.get("runsRecents")) {
            assertThat(r.get("id").asLong()).isNotEqualTo(plusAncien.getId());
            assertThat(r.get("status").asText()).isIn("DONE_OK", "DONE_KO");
        }
        JsonNode premier = d.get("runsActifs").get(0);
        assertThat(premier.get("jobId").asLong()).isEqualTo(job.getId());
        assertThat(premier.get("job").asText()).isEqualTo(job.getName());
        assertThat(premier.has("productionId")).isTrue();
        assertThat(premier.has("chaine")).isTrue();
    }

    @Test
    void vueExposeLEtatDuSuperviseur() throws Exception {
        long id = creer(nom("srv-sup")).get("agent").get("id").asLong();
        mockMvc.perform(get("/api/v1/agents/" + id))
                .andExpect(jsonPath("$.agent.superviseurMajEtat").value("AUCUNE"))
                .andExpect(jsonPath("$.agent.superviseurVersionCible").doesNotExist())
                .andExpect(jsonPath("$.agent.superviseurMajMessage").doesNotExist())
                .andExpect(jsonPath("$.agent.agentCapableMajSuperviseur").value(false));

        Agent a = agentRepository.findById(id).orElseThrow();
        a.setCapacites("MAJ_SUPERVISEUR");
        a.setSuperviseurVersion("1.0.0");
        a.setSuperviseurVersionCible("1.4.0");
        a.setSuperviseurMajEtat(com.homelab.app.agent.MajEtat.INSTALLATION);
        a.setSuperviseurMajMessage("installation en cours");
        agentRepository.save(a);

        mockMvc.perform(get("/api/v1/agents/" + id))
                .andExpect(jsonPath("$.agent.superviseurMajEtat").value("INSTALLATION"))
                .andExpect(jsonPath("$.agent.superviseurVersionCible").value("1.4.0"))
                .andExpect(jsonPath("$.agent.superviseurMajMessage").value("installation en cours"))
                .andExpect(jsonPath("$.agent.agentCapableMajSuperviseur").value(true))
                .andExpect(jsonPath("$.agent.superviseurVersion").value("1.0.0"));
    }

    @Test
    void projectionAgentChoixInchangee() {
        var composants = java.util.Arrays.stream(com.homelab.app.web.AgentController.AgentChoix.class
                .getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList();
        assertThat(composants).containsExactly("id", "nom", "etat", "suspendu");
    }

    @Test
    void unAgentConnuRecemmentEstEnLigneDansLaVue() throws Exception {
        long id = creer(nom("srv-vue")).get("agent").get("id").asLong();
        Agent a = agentRepository.findById(id).orElseThrow();
        a.setVersion("0.0.1");
        a.setProtocole(1);
        a.setHote("hote-1");
        a.setOs("Linux");
        a.setJava("21");
        a.setRepliqueConnectee("replique-a");
        a.setConnecteDepuis(Instant.now().minusSeconds(60));
        a.setDernierContact(Instant.now().minusSeconds(2));
        agentRepository.save(a);

        mockMvc.perform(get("/api/v1/agents/" + id))
                .andExpect(jsonPath("$.agent.enLigne").value(true))
                .andExpect(jsonPath("$.agent.version").value("0.0.1"))
                .andExpect(jsonPath("$.agent.hote").value("hote-1"))
                .andExpect(jsonPath("$.agent.os").value("Linux"))
                .andExpect(jsonPath("$.agent.java").value("21"))
                .andExpect(jsonPath("$.agent.protocole").value(1));

        a.setDernierContact(Instant.now().minusSeconds(120));
        agentRepository.save(a);
        mockMvc.perform(get("/api/v1/agents/" + id))
                .andExpect(jsonPath("$.agent.enLigne").value(false))
                .andExpect(jsonPath("$.agent.etat").value("HORS_LIGNE"));
    }
}
