package com.homelab.app;

import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.scheduler.ConnexionService;
import com.homelab.app.scheduler.message.ConnexionKafka;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.common.security.JaasContext;
import org.junit.jupiter.api.Test;

import javax.security.auth.login.AppConfigurationEntry;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Règles d'une connexion KAFKA (options, champs croisés) et configuration du client qui en découle. */
class ConnexionKafkaTest {

    private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIBfake\n-----END CERTIFICATE-----\n";

    private static Connexion connexion(String host, Integer port, String username, String secretRef, String options) {
        Connexion c = new Connexion();
        c.setName("kafka");
        c.setType(ConnexionType.KAFKA);
        c.setHost(host);
        c.setPort(port);
        c.setUsername(username);
        c.setSecretRef(secretRef);
        c.setOptions(options);
        return c;
    }

    private static String optionsDe(Connexion c) {
        return ConnexionService.problemeDOptions(ConnexionType.KAFKA, c.getOptions());
    }

    private static String champsDe(Connexion c) {
        return ConnexionService.problemeDeChamps(c.getType(), c.getHost(), c.getPort(), c.getUsername(),
                c.getSecretRef(), c.getOptions());
    }

    // ---- options ----

    @Test
    void optionsPlaintextValides() {
        assertThat(optionsDe(connexion("k", 9092, null, null, "{\"securityProtocol\":\"PLAINTEXT\"}"))).isNull();
    }

    @Test
    void protocoleObligatoireEtConnu() {
        assertThat(optionsDe(connexion("k", 9092, null, null, "{}"))).contains("securityProtocol");
        assertThat(optionsDe(connexion("k", 9092, null, null, "{\"securityProtocol\":\"AUCUN\"}")))
                .contains("securityProtocol");
    }

    @Test
    void mecanismeSaslObligatoireAvecSaslEtInterditSans() {
        assertThat(optionsDe(connexion("k", 9092, "u", "A-x", "{\"securityProtocol\":\"SASL_PLAINTEXT\"}")))
                .contains("saslMechanism");
        assertThat(optionsDe(connexion("k", 9092, "u", "A-x",
                "{\"securityProtocol\":\"SASL_SSL\",\"saslMechanism\":\"GSSAPI\"}"))).contains("saslMechanism");
        assertThat(optionsDe(connexion("k", 9092, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"saslMechanism\":\"PLAIN\"}"))).contains("saslMechanism");
        for (String mecanisme : new String[]{"PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512"}) {
            assertThat(optionsDe(connexion("k", 9092, "u", "A-x",
                    "{\"securityProtocol\":\"SASL_SSL\",\"saslMechanism\":\"" + mecanisme + "\"}"))).isNull();
        }
    }

    @Test
    void optionsInconnuesOuDangereusesRefuseesParListeBlanche() {
        for (String interdite : new String[]{"sasl.jaas.config", "key.serializer", "partitioner.class",
                "ssl.endpoint.identification.algorithm", "security.providers", "interceptor.classes",
                "bootstrap.servers", "producerProps"}) {
            String probleme = optionsDe(connexion("k", 9092, null, null,
                    "{\"securityProtocol\":\"PLAINTEXT\",\"" + interdite + "\":\"x\"}"));
            assertThat(probleme).as(interdite).contains("Option Kafka non autorisée").contains(interdite);
        }
    }

    @Test
    void secretDansLesOptionsRefuseParLeControleGeneral() {
        assertThat(optionsDe(connexion("k", 9092, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"password\":\"x\"}"))).contains("secret");
    }

    @Test
    void autoriteDeCertificationSeulementAvecTlsEtSansCleprivee() {
        String ssl = "{\"securityProtocol\":\"SSL\",\"caPem\":" + json(PEM) + "}";
        assertThat(optionsDe(connexion("k", 9093, null, null, ssl))).isNull();
        assertThat(optionsDe(connexion("k", 9092, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"caPem\":" + json(PEM) + "}"))).contains("caPem");
        assertThat(optionsDe(connexion("k", 9093, null, null,
                "{\"securityProtocol\":\"SSL\",\"caPem\":\"pas un certificat\"}"))).contains("caPem");
        assertThat(optionsDe(connexion("k", 9093, null, null, "{\"securityProtocol\":\"SSL\",\"caPem\":"
                + json(PEM + "-----BEGIN PRIVATE KEY-----\nxx\n-----END PRIVATE KEY-----\n") + "}")))
                .contains("clé privée");
        assertThat(optionsDe(connexion("k", 9093, null, null, "{\"securityProtocol\":\"SSL\",\"caPem\":"
                + json(PEM + "x".repeat(40_000)) + "}"))).contains("caPem");
    }

    private static String json(String texte) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(texte);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- champs croisés ----

    @Test
    void serveurDAmorcageParHoteOuParOptionsMaisPasLesDeuxNiAucun() {
        String plain = "{\"securityProtocol\":\"PLAINTEXT\"}";
        assertThat(champsDe(connexion("kafka.homelab.local", 9092, null, null, plain))).isNull();
        assertThat(champsDe(connexion("kafka.homelab.local", null, null, null, plain))).isNull();
        assertThat(champsDe(connexion(null, null, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"bootstrapServers\":\"a:9092,b:9093\"}"))).isNull();
        assertThat(champsDe(connexion(null, null, null, null, plain))).contains("amorçage");
        assertThat(champsDe(connexion("h", 9092, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"bootstrapServers\":\"a:9092\"}"))).contains("amorçage");
    }

    @Test
    void amorcageMalForme() {
        for (String mauvais : new String[]{"", "a", "a:port", "a:0", "a:70000", "http://a:9092", "a:9092,,b:9092",
                "a b:9092", "a:9092;b:9092", "-a:9092"}) {
            assertThat(champsDe(connexion(null, null, null, null,
                    "{\"securityProtocol\":\"PLAINTEXT\",\"bootstrapServers\":" + json(mauvais) + "}")))
                    .as(mauvais).contains("bootstrapServers");
        }
        assertThat(champsDe(connexion("h", 70000, null, null, "{\"securityProtocol\":\"PLAINTEXT\"}")))
                .contains("port");
        assertThat(champsDe(connexion("h:9092", null, null, null, "{\"securityProtocol\":\"PLAINTEXT\"}")))
                .contains("hôte");
        String onze = String.join(",", java.util.Collections.nCopies(11, "a:9092"));
        assertThat(champsDe(connexion(null, null, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"bootstrapServers\":\"" + onze + "\"}"))).contains("10");
    }

    @Test
    void identifiantEtSecretObligatoiresAvecSaslInterditsSans() {
        String sasl = "{\"securityProtocol\":\"SASL_SSL\",\"saslMechanism\":\"SCRAM-SHA-512\"}";
        assertThat(champsDe(connexion("k", 9093, "u", "app-kafka-pwd", sasl))).isNull();
        assertThat(champsDe(connexion("k", 9093, null, "app-kafka-pwd", sasl))).contains("identifiant");
        assertThat(champsDe(connexion("k", 9093, "u", null, sasl))).contains("secretRef");
        String plain = "{\"securityProtocol\":\"PLAINTEXT\"}";
        assertThat(champsDe(connexion("k", 9092, "u", null, plain))).contains("SASL");
        assertThat(champsDe(connexion("k", 9092, null, "app-kafka-pwd", plain))).contains("SASL");
    }

    @Test
    void lesAutresTypesNeSontPasConcernes() {
        assertThat(ConnexionService.problemeDeChamps(ConnexionType.JDBC, null, null, null, null, "{}")).isNull();
        assertThat(ConnexionService.problemeDeChamps(ConnexionType.SSH, null, null, null, null, "{}")).isNull();
    }

    // ---- configuration du client ----

    @Test
    void configurationPlaintextParDefautDePort() {
        Map<String, Object> cfg = ConnexionKafka.configuration(
                connexion("kafka.homelab.local", null, null, null, "{\"securityProtocol\":\"PLAINTEXT\"}"), null);
        assertThat(cfg).containsEntry("bootstrap.servers", "kafka.homelab.local:9092")
                .containsEntry("security.protocol", "PLAINTEXT")
                .doesNotContainKeys("sasl.jaas.config", "sasl.mechanism", "ssl.truststore.type");
    }

    @Test
    void configurationListeDeServeursDesOptions() {
        Map<String, Object> cfg = ConnexionKafka.configuration(connexion(null, null, null, null,
                "{\"securityProtocol\":\"PLAINTEXT\",\"bootstrapServers\":\"a:9092, b:9093\"}"), null);
        assertThat(cfg).containsEntry("bootstrap.servers", "a:9092,b:9093");
    }

    @Test
    void configurationScramSurTlsAvecAutoriteEtVerificationDuNom() {
        Map<String, Object> cfg = ConnexionKafka.configuration(connexion("k", 9093, "scheduler", "A-x",
                "{\"securityProtocol\":\"SASL_SSL\",\"saslMechanism\":\"SCRAM-SHA-512\",\"caPem\":" + json(PEM) + "}"),
                "s3cr3t");
        assertThat(cfg).containsEntry("security.protocol", "SASL_SSL")
                .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
                .containsEntry("ssl.endpoint.identification.algorithm", "https")
                .containsEntry("ssl.truststore.type", "PEM")
                .containsEntry("ssl.truststore.certificates", PEM);
        assertThat((String) cfg.get("sasl.jaas.config")).isEqualTo(
                "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"scheduler\" "
                        + "password=\"s3cr3t\";");
    }

    @Test
    void configurationTlsSansAutoritePourLeMagasinDuJvm() {
        Map<String, Object> cfg = ConnexionKafka.configuration(
                connexion("k", 9093, null, null, "{\"securityProtocol\":\"SSL\"}"), null);
        assertThat(cfg).containsEntry("security.protocol", "SSL")
                .containsEntry("ssl.endpoint.identification.algorithm", "https")
                .doesNotContainKeys("ssl.truststore.type", "ssl.truststore.certificates");
    }

    @Test
    void mecanismePlainUtiliseLeModulePlain() {
        Map<String, Object> cfg = ConnexionKafka.configuration(connexion("k", 9092, "u", "A-x",
                "{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"PLAIN\"}"), "pw");
        assertThat((String) cfg.get("sasl.jaas.config")).startsWith("org.apache.kafka.common.security.plain.PlainLoginModule required");
    }

    /** Un guillemet ou un antislash dans le mot de passe ne doit pas ouvrir une clause JAAS : aller-retour exact. */
    @Test
    void jaasEchappeEtRelitExactementLeMotDePasseEtLIdentifiant() {
        String motDePasse = "p\"w\\d\";x=y // z";
        String identifiant = "u\"ser\\";
        Map<String, Object> cfg = ConnexionKafka.configuration(connexion("k", 9092, identifiant, "A-x",
                "{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"SCRAM-SHA-256\"}"), motDePasse);
        JaasContext contexte = JaasContext.loadClientContext(Map.of(
                SaslConfigs.SASL_MECHANISM, "SCRAM-SHA-256",
                SaslConfigs.SASL_JAAS_CONFIG, new Password((String) cfg.get("sasl.jaas.config"))));
        assertThat(contexte.configurationEntries()).hasSize(1);
        AppConfigurationEntry entree = contexte.configurationEntries().get(0);
        assertThat(entree.getOptions().get("password")).isEqualTo(motDePasse);
        assertThat(entree.getOptions().get("username")).isEqualTo(identifiant);
        assertThat(entree.getOptions()).hasSize(2); // aucune clause injectée
    }

    @Test
    void secretsAMasquerContientLaFormeEchappeeJaas() {
        Set<String> formes = ConnexionKafka.formesDuSecret("p\"w\\d");
        assertThat(formes).contains("p\"w\\d", "p\\\"w\\\\d");
    }
}
