package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.JobRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** API des connexions KAFKA : validation des options (400), cloisonnement des secrets, garde de suppression. */
@SpringBootTest
@AutoConfigureMockMvc
class ConnexionKafkaApiTest {

    /** Le nom d'une connexion est unique globalement (#281) : chaque test repart d'une table vide. */
    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.ConnexionRepository depotPourNettoyage;

    @org.junit.jupiter.api.BeforeEach
    void viderLesConnexions() {
        depotPourNettoyage.deleteAll();
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PLAINTEXT = "{\"securityProtocol\":\"PLAINTEXT\"}";
    private static final String SCRAM =
            "{\"securityProtocol\":\"SASL_SSL\",\"saslMechanism\":\"SCRAM-SHA-512\"}";

    @Autowired MockMvc mockMvc;

    @Autowired JobRepository jobRepository;

    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired com.homelab.app.repository.ChainRepository chainRepository;

    private Environment environnement() {
        return environmentRepository.save(new Environment("KF" + SEQ.incrementAndGet() + "_" + System.nanoTime() % 1_000_000_000L));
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

    private String corps(Long appId, String nom, String host, Integer port, String username, String secretRef,
                         String options) throws Exception {
        ObjectNode n = MAPPER.createObjectNode();
        n.put("environmentId", appId);
        n.put("name", nom);
        n.put("type", "KAFKA");
        if (host != null) {
            n.put("host", host);
        }
        if (port != null) {
            n.put("port", port);
        }
        if (username != null) {
            n.put("username", username);
        }
        if (secretRef != null) {
            n.put("secretRef", secretRef);
        }
        n.put("options", options);
        return MAPPER.writeValueAsString(n);
    }

    private MvcResult creer(String corps, int statut) throws Exception {
        return mockMvc.perform(post("/api/v1/connexions").contentType("application/json").content(corps))
                .andExpect(status().is(statut)).andReturn();
    }

    @Test
    void creeUneConnexionPlaintextEtLaRelitSansSecret() throws Exception {
        Environment app = environnement();
        MvcResult r = creer(corps(app.getId(), "kafka-homelab", "kafka.homelab.local", 9092, null, null, PLAINTEXT), 200);
        JsonNode vue = MAPPER.readTree(r.getResponse().getContentAsString());
        assertThat(vue.get("type").asText()).isEqualTo("KAFKA");
        assertThat(vue.fieldNames()).toIterable().doesNotContain("password", "secret", "motDePasse");
        long id = vue.get("id").asLong();
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/connexions/" + id)).andExpect(status().isOk());
    }

    @Test
    void creeUneConnexionSaslAvecSecretDeLEnvironnement() throws Exception {
        Environment app = environnement();
        creer(corps(app.getId(), "kafka-prod", "k", 9093, "scheduler", app.getCode() + "-kafka/pwd", SCRAM), 200);
    }

    @Test
    void optionsKafkaInvalides400() throws Exception {
        Environment app = environnement();
        for (String options : new String[]{
                "{}", "pas du json", "{\"securityProtocol\":\"AUCUN\"}",
                "{\"securityProtocol\":\"PLAINTEXT\",\"sasl.jaas.config\":\"x\"}",
                "{\"securityProtocol\":\"PLAINTEXT\",\"key.serializer\":\"com.x.Y\"}",
                "{\"securityProtocol\":\"PLAINTEXT\",\"ssl.endpoint.identification.algorithm\":\"\"}",
                "{\"securityProtocol\":\"PLAINTEXT\",\"password\":\"x\"}",
                "{\"securityProtocol\":\"SASL_SSL\"}"}) {
            creer(corps(app.getId(), "k" + SEQ.incrementAndGet(), "k", 9092, null, null, options), 400);
        }
    }

    @Test
    void optionDangereuseNommeeDansLeMessage() throws Exception {
        MvcResult r = creer(corps(environnement().getId(), "x", "k", 9092, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"sasl.jaas.config\":\"x\"}"), 400);
        assertThat(r.getResponse().getContentAsString()).contains("sasl.jaas.config");
    }

    @Test
    void champsIncoherents400() throws Exception {
        Environment app = environnement();
        String ref = app.getCode() + "-kafka/pwd";
        // aucun serveur d'amorçage, ou les deux
        creer(corps(app.getId(), "a", null, null, null, null, PLAINTEXT), 400);
        creer(corps(app.getId(), "b", "k", 9092, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"bootstrapServers\":\"a:9092\"}"), 400);
        // SASL sans identifiant ou sans secret ; identifiant avec un protocole sans SASL
        creer(corps(app.getId(), "c", "k", 9093, null, ref, SCRAM), 400);
        creer(corps(app.getId(), "d", "k", 9093, "u", null, SCRAM), 400);
        creer(corps(app.getId(), "e", "k", 9092, "u", ref, PLAINTEXT), 400);
        // hôte avec schéma, port hors plage
        creer(corps(app.getId(), "f", "http://k", 9092, null, null, PLAINTEXT), 400);
        creer(corps(app.getId(), "g", "k", 99999, null, null, PLAINTEXT), 400);
    }

    @Test
    void secretDUnAutreEnvironnementRefuse400() throws Exception {
        Environment app = environnement();
        MvcResult r = creer(corps(app.getId(), "kafka-prod", "k", 9093, "scheduler", "AUTRE-kafka/pwd", SCRAM), 400);
        assertThat(r.getResponse().getContentAsString()).contains("hors de l'environnement");
    }

    @Test
    void modificationAvecOptionsInvalides400() throws Exception {
        Environment app = environnement();
        long id = MAPPER.readTree(creer(corps(app.getId(), "kafka", "k", 9092, null, null, PLAINTEXT), 200)
                .getResponse().getContentAsString()).get("id").asLong();
        mockMvc.perform(put("/api/v1/connexions/" + id).contentType("application/json")
                        .content(corps(app.getId(), "kafka", "k", 9092, null, null,
                                "{\"securityProtocol\":\"PLAINTEXT\",\"partitioner.class\":\"x\"}")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/connexions/" + id).contentType("application/json")
                        .content(corps(app.getId(), "kafka", "k2", 9092, null, null, PLAINTEXT)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.host").value("k2"));
    }

    @Test
    void suppressionEtRenommageRefusesSiUnJobMessageLaReference409() throws Exception {
        Environment app = environnement();
        long id = MAPPER.readTree(creer(corps(app.getId(), "kafka", "k", 9092, null, null, PLAINTEXT), 200)
                .getResponse().getContentAsString()).get("id").asLong();
        Job job = new Job();
        rattacher(job, app);
        job.setName("publier-commande");
        job.setType(JobType.MESSAGE);
        job.setTaskPayload("{\"connexion\":\"kafka\",\"topic\":\"commandes\",\"value\":\"x\"}");
        jobRepository.save(job);

        mockMvc.perform(delete("/api/v1/connexions/" + id)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("publier-commande")));
        mockMvc.perform(put("/api/v1/connexions/" + id).contentType("application/json")
                        .content(corps(app.getId(), "autre-nom", "k", 9092, null, null, PLAINTEXT)))
                .andExpect(status().isConflict());
    }
}
