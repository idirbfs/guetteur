package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des connexions : CRUD, secrets absents des réponses et de l'audit, garde de suppression. */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionControllerTest {

    /** Le nom d'une connexion est unique globalement (#281) : chaque test repart d'une table vide. */
    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.ConnexionRepository depotPourNettoyage;

    @org.junit.jupiter.api.BeforeEach
    void viderLesConnexions() {
        depotPourNettoyage.deleteAll();
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String URL_JDBC = "{\"url\":\"jdbc:postgresql://h-secrete.local:5432/b\"}";

    @Autowired MockMvc mockMvc;

    @Autowired JobRepository jobRepository;
    @Autowired AuditLogRepository auditRepository;

    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired com.homelab.app.repository.ChainRepository chainRepository;

    private Environment environnement() {
        return environmentRepository.save(new Environment("CX" + SEQ.incrementAndGet() + "_" + System.nanoTime() % 1_000_000_000L));
    }

    /** Rattache un job à une chaîne de l'environnement (le moteur résout les connexions par l'environnement de la chaîne). */
    private void rattacher(Job job, Environment env) {
        Environment legacy = new Environment();
        legacy.setCode("L" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        legacy = environmentRepository.save(legacy);
        Chain chaine = new Chain();
        chaine.setEnvironment(env);
        chaine.setName("chaine-" + SEQ.incrementAndGet());
        chaine = chainRepository.save(chaine);
        job.setChainId(chaine.getId());
    }

    private String corps(Long appId, String nom, String type, String secretRef, String options) throws Exception {
        var n = MAPPER.createObjectNode();
        n.put("environmentId", appId);
        n.put("name", nom);
        n.put("type", type);
        n.put("username", "scheduler");
        if (secretRef != null) {
            n.put("secretRef", secretRef);
        }
        if (options != null) {
            n.put("options", options);
        }
        return MAPPER.writeValueAsString(n);
    }

    /** Référence de secret autorisée pour l'application : préfixée par son code. */
    private static String ref(Environment app) {
        return app.getCode() + "-db/pwd";
    }

    private long creer(Environment app, String nom) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), nom, "JDBC", ref(app), URL_JDBC)))
                .andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString()).get("id").asLong();
    }

    @Test
    void creeEtLitSansValeurDeSecret() throws Exception {
        Environment app = environnement();
        long id = creer(app, "prod");

        MvcResult r = mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.secretRef").value(ref(app)))
                .andExpect(jsonPath("$.name").value("prod")).andReturn();
        JsonNode vue = MAPPER.readTree(r.getResponse().getContentAsString());
        assertThat(vue.fieldNames()).toIterable().doesNotContain("password", "secret", "motDePasse");

        mockMvc.perform(get("/api/v1/connexions?environmentId=" + app.getId()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
    }

    @Test
    void doubleMapping() throws Exception {
        long id = creer(environnement(), "prod");
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk());
    }

    @Test
    void nomDuplique409() throws Exception {
        Environment app = environnement();
        creer(app, "prod");
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "prod", "JDBC", null, URL_JDBC)))
                .andExpect(status().isConflict());
    }

    @Test
    void nomInvalide400() throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(environnement().getId(), "nom invalide!", "JDBC", null, URL_JDBC)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void optionsJdbcSansUrl400() throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(environnement().getId(), "x", "JDBC", null, "{\"foo\":1}")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(environnement().getId(), "y", "JDBC", null, "pas du json")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void optionsSshSansEmpreinte400() throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(environnement().getId(), "x", "SSH", null, "{\"auth\":\"PASSWORD\"}")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void environnementNonModifiable400() throws Exception {
        Environment a = environnement();
        long id = creer(a, "prod");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/connexions/" + id)
                        .contentType("application/json")
                        .content(corps(environnement().getId(), "prod", "JDBC", null, URL_JDBC)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void suppressionRefuseeSiUnJobLaReference409() throws Exception {
        Environment app = environnement();
        long id = creer(app, "prod");
        Job job = new Job();
        rattacher(job, app);
        job.setName("requete-nocturne");
        job.setType(JobType.SQL_SCRIPT);
        job.setTaskPayload("{\"connexion\":\"prod\",\"sql\":\"SELECT 1\"}");
        jobRepository.save(job);
        Job autre = new Job(); // payload non JSON : ignoré, ne fait pas échouer la garde
        rattacher(autre, app);
        autre.setName("ssh-sans-json");
        autre.setType(JobType.SSH);
        autre.setTaskPayload("pas du json");
        jobRepository.save(autre);

        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("requete-nocturne")));

        jobRepository.delete(job);
        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isNotFound());
    }

    @Test
    void suppressionRefuseeSiUnJobSftpOuFileWatchLaReference409() throws Exception {
        Environment app = environnement();
        MvcResult cree = mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "srv", "SSH", app.getCode() + "_mdp",
                                "{\"hostKeySha256\":\"SHA256:x\",\"auth\":\"PASSWORD\"}")))
                .andExpect(status().isOk()).andReturn();
        long id = MAPPER.readTree(cree.getResponse().getContentAsString()).get("id").asLong();
        Job transfert = new Job();
        rattacher(transfert, app);
        transfert.setName("depose-fichier");
        transfert.setType(JobType.SFTP);
        transfert.setTaskPayload("{\"connexion\":\"srv\",\"operation\":\"LIST\",\"remote\":\"/\"}");
        jobRepository.save(transfert);
        Job attente = new Job();
        rattacher(attente, app);
        attente.setName("attend-fichier");
        attente.setType(JobType.FILE_WATCH);
        attente.setTaskPayload("{\"connexion\":\"srv\",\"path\":\"/in/x\",\"mode\":\"APPEARS\"}");
        jobRepository.save(attente);
        Job locale = new Job(); // surveillance locale : aucune connexion, ne retient rien
        rattacher(locale, app);
        locale.setName("attend-local");
        locale.setType(JobType.FILE_WATCH);
        locale.setTaskPayload("{\"path\":\"in/x\",\"mode\":\"APPEARS\"}");
        jobRepository.save(locale);

        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("depose-fichier")))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("attend-fichier")))
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("attend-local"))));

        jobRepository.delete(transfert);
        jobRepository.delete(attente);
        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isOk());
    }

    @Test
    void auditSansSecretNiOptions() throws Exception {
        Environment app = environnement();
        long id = creer(app, "prod");
        List<AuditLog> entrees = auditRepository.findAll().stream()
                .filter(a -> ("connexion " + id).equals(a.getTarget())).toList();
        assertThat(entrees).hasSize(1);
        assertThat(entrees.get(0).getAction()).isEqualTo("CREATE_CONNEXION");
        assertThat(entrees.get(0).getDetails()).doesNotContain(ref(app)).doesNotContain("h-secrete.local");
    }

    @Test
    void renommageRefuseSiUnJobLaReference409() throws Exception {
        Environment app = environnement();
        long id = creer(app, "prod");
        Job job = new Job();
        rattacher(job, app);
        job.setName("requete");
        job.setType(JobType.SQL_SCRIPT);
        job.setTaskPayload("{\"connexion\":\"prod\",\"sql\":\"SELECT 1\"}");
        jobRepository.save(job);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/connexions/" + id)
                        .contentType("application/json")
                        .content(corps(app.getId(), "prod2", "JDBC", ref(app), URL_JDBC)))
                .andExpect(status().isConflict());
    }

    private void refuse(Environment app, String type, String secretRef, String options, String fragment) throws Exception {
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "x" + SEQ.incrementAndGet(), type, secretRef, options)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString(fragment)));
    }

    @Test
    void referenceDeSecretHorsDeLEnvironnementRefusee400() throws Exception {
        Environment app = environnement();
        refuse(app, "JDBC", "DB_PASSWORD", URL_JDBC, "Référence de secret");
        refuse(app, "JDBC", "autre-app-db/pwd", URL_JDBC, "Référence de secret");
        // préfixe partiel : « CX1 » ne donne pas accès à « CX12-… »
        refuse(app, "JDBC", app.getCode() + "2-db/pwd", URL_JDBC, "Référence de secret");
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "ok", "JDBC", ref(app), URL_JDBC)))
                .andExpect(status().isOk());
        // sans référence : accepté (base sans mot de passe)
        mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                        .content(corps(app.getId(), "sans-secret", "JDBC", null, URL_JDBC)))
                .andExpect(status().isOk());
    }

    @Test
    void secretDansLesOptionsRefuse400() throws Exception {
        Environment app = environnement();
        refuse(app, "JDBC", null, "{\"url\":\"jdbc:postgresql://h/b?user=u&password=mdp\"}", "secretRef");
        refuse(app, "JDBC", null, "{\"url\":\"jdbc:postgresql://u:mdp@h/b\"}", "secretRef");
        refuse(app, "JDBC", null, "{\"url\":\"jdbc:postgresql://h/b\",\"driverProps\":{\"Password\":\"mdp\"}}", "secretRef");
        refuse(app, "SSH", null, "{\"hostKeySha256\":\"SHA256:x\",\"privateKey\":\"-----BEGIN\"}", "secretRef");
    }

    @Test
    void optionsDePiloteDangereusesRefusees400() throws Exception {
        Environment app = environnement();
        refuse(app, "JDBC", null, "{\"url\":\"jdbc:mysql://h/b?allowLoadLocalInfile=true\"}", "Option de pilote interdite");
        refuse(app, "JDBC", null, "{\"url\":\"jdbc:mysql://h/b\",\"driverProps\":{\"autoDeserialize\":\"true\"}}", "Option de pilote interdite");
        refuse(app, "JDBC", null, "{\"url\":\"jdbc:postgresql://h/b\",\"driverProps\":{\"socketFactory\":\"x.Y\"}}", "Option de pilote interdite");
    }

    @Test
    void urlJdbcDUnPiloteNonPrevuRefusee400() throws Exception {
        refuse(environnement(), "JDBC", null, "{\"url\":\"jdbc:sqlite:/etc/passwd\"}", "Pilote JDBC non autorisé");
    }

    @Test
    void creationConcurrenteDuMemeNomDonne409() throws Exception {
        Environment app = environnement();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            java.util.List<java.util.concurrent.Future<Integer>> codes = new java.util.ArrayList<>();
            for (int i = 0; i < 6; i++) {
                codes.add(pool.submit(() -> mockMvc.perform(post("/api/v1/connexions").contentType("application/json")
                                .content(corps(app.getId(), "course", "JDBC", null, URL_JDBC)))
                        .andReturn().getResponse().getStatus()));
            }
            java.util.List<Integer> statuts = new java.util.ArrayList<>();
            for (var f : codes) {
                statuts.add(f.get());
            }
            assertThat(statuts).containsOnly(200, 409);
            assertThat(statuts.stream().filter(c -> c == 200).count()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
