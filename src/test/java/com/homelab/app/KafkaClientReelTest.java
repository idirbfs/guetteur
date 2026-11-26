package com.homelab.app;

import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.scheduler.message.ConnexionKafka;
import com.homelab.app.scheduler.message.FabriqueProducteurKafka;
import com.homelab.app.scheduler.message.SondeKafka;
import com.homelab.app.scheduler.message.SondeKafkaAdmin;
import org.apache.kafka.clients.producer.Producer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Les vrais clients Kafka, SANS broker : la configuration produite par {@link ConnexionKafka} doit être
 * acceptée telle quelle par le client (analyse JAAS, certificat PEM, protocoles). Aucune connexion n'aboutit.
 */
class KafkaClientReelTest {

    private static final String PEM = """
            -----BEGIN CERTIFICATE-----
            MIIBiTCCAS+gAwIBAgIUbMeMAS0A/eXHY2CCO6CtIXF5JTUwCgYIKoZIzj0EAwIw
            GjEYMBYGA1UEAwwPdGVzdC1jYS1hcHAwMDAwMB4XDTI2MTEwOTIyNTkxMVoXDTM2
            MTEwNjIyNTkxMVowGjEYMBYGA1UEAwwPdGVzdC1jYS1hcHAwMDAwMFkwEwYHKoZI
            zj0CAQYIKoZIzj0DAQcDQgAEAj5HWDPN/F+If23R0QIHOA0LSarocghRrB8QryDy
            0zhwvGWUEplTaTIy6XMyrX7NoGIM9AcXghvgNAHd6foP86NTMFEwHQYDVR0OBBYE
            FCnqbKbjGMdrPYw78Y0YS8o0DJ3+MB8GA1UdIwQYMBaAFCnqbKbjGMdrPYw78Y0Y
            S8o0DJ3+MA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIhAIVfl9Ei
            yQ1N/M8BgxUsgzZ7Ki9KaaMBD0nS3kslcGGhAiBDqAZjzM2OoPiSaeQrhcabqb0V
            ys9fHCjX+QT/KsBWLQ==
            -----END CERTIFICATE-----
            """;

    private static Connexion connexion(int port, String username, String options) {
        Connexion c = new Connexion();
        c.setName("kafka");
        c.setType(ConnexionType.KAFKA);
        c.setHost("127.0.0.1");
        c.setPort(port);
        c.setUsername(username);
        c.setOptions(options);
        return c;
    }

    private static String json(String texte) throws Exception {
        return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(texte);
    }

    private static void creerEtFermer(Map<String, Object> cfg) {
        Map<String, Object> complete = new HashMap<>(cfg);
        complete.put("delivery.timeout.ms", 1000);
        complete.put("linger.ms", 0); // Kafka 4 : 5 ms par défaut, delivery.timeout.ms doit être >= linger + request
        complete.put("request.timeout.ms", 1000);
        complete.put("max.block.ms", 1000);
        complete.put("acks", "all");
        complete.put("enable.idempotence", true);
        Producer<String, String> producteur = new FabriqueProducteurKafka().creer(complete);
        producteur.close(Duration.ZERO);
    }

    @Test
    void producteurPlaintextConstruitSansSeConnecter() {
        creerEtFermer(ConnexionKafka.configuration(
                connexion(1, null, "{\"securityProtocol\":\"PLAINTEXT\"}"), null));
    }

    @Test
    void producteurSaslScramSurTlsAvecAutoritePemConstruit() throws Exception {
        creerEtFermer(ConnexionKafka.configuration(connexion(1, "scheduler",
                "{\"securityProtocol\":\"SASL_SSL\",\"saslMechanism\":\"SCRAM-SHA-512\",\"caPem\":" + json(PEM) + "}"),
                "p\"w\\d"));
    }

    @Test
    void producteurSaslPlainEtTlsDuJvmConstruit() {
        creerEtFermer(ConnexionKafka.configuration(connexion(1, "u",
                "{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"PLAIN\"}"), "mdp"));
        creerEtFermer(ConnexionKafka.configuration(connexion(1, null, "{\"securityProtocol\":\"SSL\"}"), null));
    }

    @Test
    void autoritePemInvalideRefuseeParLeClient() throws Exception {
        assertThatThrownBy(() -> creerEtFermer(ConnexionKafka.configuration(connexion(1, null,
                "{\"securityProtocol\":\"SSL\",\"caPem\":" + json("-----BEGIN CERTIFICATE-----\npas un certificat\n"
                        + "-----END CERTIFICATE-----\n") + "}"), null))).isInstanceOf(Exception.class);
    }

    @Test
    void sondeAdminSurUnPortFermeEchoueDansLeDelai() {
        long debut = System.nanoTime();
        assertThatThrownBy(() -> new SondeKafkaAdmin().sonder(
                ConnexionKafka.configuration(connexion(1, null, "{\"securityProtocol\":\"PLAINTEXT\"}"), null),
                Duration.ofSeconds(2))).isInstanceOf(Exception.class);
        assertThat(Duration.ofNanos(System.nanoTime() - debut)).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void clusterDecritSesTopics() {
        SondeKafka.Cluster c = new SondeKafka.Cluster(2, java.util.List.of("a", "b"));
        assertThat(c.brokers()).isEqualTo(2);
        assertThat(c.topics()).containsExactly("a", "b");
    }
}
