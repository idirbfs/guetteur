package com.homelab.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.KafkaTestSupport.Doubles;
import com.homelab.app.KafkaTestSupport.SecretsDeTest;
import com.homelab.app.KafkaTestSupport.SondeDeTest;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.scheduler.message.SondeKafka;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /connexions/{id}/test pour une connexion KAFKA : cluster atteint, topics listés, jamais de secret. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(Doubles.class)
class ConnexionTestKafkaTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement propre au test (code = code de l'application de test, préfixe des secrets). */
    private com.homelab.app.domain.Environment environnementD(com.homelab.app.domain.Application a) {
        return envRepoD.save(new com.homelab.app.domain.Environment(a.getCode()));
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = KafkaTestSupport.SECRET;

    @Autowired MockMvc mockMvc;
    @Autowired SondeDeTest sonde;
    @Autowired SecretsDeTest secrets;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ConnexionRepository connexionRepository;

    @BeforeEach
    void reinitialiser() {
        sonde.reinitialiser();
        secrets.lectures.set(0);
    }

    private Connexion connexion(String secretRef, String options, String username) {
        Application a = new Application();
        a.setCode("TK" + SEQ.incrementAndGet() + "_" + System.nanoTime());
        a.setName("App test Kafka");
        a = applicationRepository.save(a);
        Connexion c = new Connexion();
        c.setEnvironment(environnementD(a));
        c.setName("cluster");
        c.setType(ConnexionType.KAFKA);
        c.setHost("kafka.homelab.local");
        c.setPort(9092);
        c.setUsername(username);
        c.setSecretRef(secretRef == null ? null : a.getCode() + secretRef);
        c.setOptions(options);
        return connexionRepository.save(c);
    }

    private JsonNode tester(Connexion c) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/connexions/" + c.getId() + "/test"))
                .andExpect(status().isOk()).andReturn();
        return MAPPER.readTree(r.getResponse().getContentAsString());
    }

    @Test
    void clusterAtteintBrokersEtTopicsListes() throws Exception {
        sonde.resultat = new SondeKafka.Cluster(3, List.of("commandes", "evenements"));
        JsonNode r = tester(connexion(null, "{\"securityProtocol\":\"PLAINTEXT\"}", null));
        assertThat(r.get("ok").asBoolean()).isTrue();
        assertThat(r.get("message").asText()).contains("3 broker(s)").contains("2 topic(s)")
                .contains("commandes").contains("evenements");
        assertThat(sonde.configurations.get(0)).containsEntry("bootstrap.servers", "kafka.homelab.local:9092")
                .containsEntry("security.protocol", "PLAINTEXT");
    }

    @Test
    void listeDeTopicsBorneAuMessage() throws Exception {
        sonde.resultat = new SondeKafka.Cluster(1, java.util.stream.IntStream.range(0, 25)
                .mapToObj(i -> String.format("topic-%02d", i)).toList());
        JsonNode r = tester(connexion(null, "{\"securityProtocol\":\"PLAINTEXT\"}", null));
        assertThat(r.get("message").asText()).contains("25 topic(s)").contains("topic-09")
                .doesNotContain("topic-10").contains("…");
    }

    @Test
    void echecDeLaSondeSansSecretDansLaReponse() throws Exception {
        sonde.erreur = new java.util.concurrent.ExecutionException(
                new org.apache.kafka.common.errors.SaslAuthenticationException(
                        "Authentification SCRAM refusée avec " + SECRET));
        JsonNode r = tester(connexion("-kpwd",
                "{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"SCRAM-SHA-256\"}", "scheduler"));
        assertThat(r.get("ok").asBoolean()).isFalse();
        assertThat(r.get("message").asText()).contains("Authentification SCRAM refusée").doesNotContain(SECRET);
        // la configuration SASL a bien été construite avec le secret résolu
        assertThat((String) sonde.configurations.get(0).get("sasl.jaas.config")).contains(SECRET);
    }

    @Test
    void secretHorsApplicationRefuseSansLireLeSecret() throws Exception {
        Connexion c = connexion("-kpwd",
                "{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"PLAIN\"}", "scheduler");
        c.setSecretRef("AUTRE-kpwd");
        connexionRepository.save(c);
        JsonNode r = tester(c);
        assertThat(r.get("ok").asBoolean()).isFalse();
        assertThat(r.get("message").asText()).contains("hors de l'environnement");
        assertThat(secrets.lectures.get()).isZero();
        assertThat(sonde.configurations).isEmpty();
    }

    @Test
    void secretIntrouvableNommeLaReferenceSansValeur() throws Exception {
        JsonNode r = tester(connexion("-absent",
                "{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"PLAIN\"}", "scheduler"));
        assertThat(r.get("ok").asBoolean()).isFalse();
        assertThat(r.get("message").asText()).contains("Secret introuvable").endsWith("-absent");
    }

    @Test
    void optionsInvalidesCreeesHorsApiSignalees() throws Exception {
        JsonNode r = tester(connexion(null, "{\"securityProtocol\":\"PLAINTEXT\",\"sasl.jaas.config\":\"x\"}", null));
        assertThat(r.get("ok").asBoolean()).isFalse();
        assertThat(r.get("message").asText()).contains("sasl.jaas.config");
        assertThat(sonde.configurations).isEmpty();
    }

    @Test
    void doubleMappingDuTest() throws Exception {
        Connexion c = connexion(null, "{\"securityProtocol\":\"PLAINTEXT\"}", null);
        mockMvc.perform(post("/api/connexions/" + c.getId() + "/test")).andExpect(status().isOk());
    }
}
