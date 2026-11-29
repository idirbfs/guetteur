package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.KafkaTestSupport.Doubles;
import com.homelab.app.KafkaTestSupport.FabriqueDeTest;
import com.homelab.app.KafkaTestSupport.SecretsDeTest;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.run.executors.MessageExecutor;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Jobs MESSAGE : publication Kafka simulée par un MockProducer (aucun broker), variables, secrets, délai, abort. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(Doubles.class)
class MessageExecutorTest {

    /** Le nom d'une connexion est unique globalement (#281) : chaque test rend la table vide. */
    @org.springframework.beans.factory.annotation.Autowired
    com.homelab.app.repository.ConnexionRepository depotPourNettoyage;

    @org.junit.jupiter.api.AfterEach
    void viderLesConnexions() {
        depotPourNettoyage.deleteAll();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement du test (code = code de l'application de test, préfixe des secrets) : chaîne et connexions s'y résolvent. */
    private com.homelab.app.domain.Environment environnementD() {
        return environnementD(app);
    }

    private com.homelab.app.domain.Environment environnementD(Environment a) {
        return envRepoD.findByCode(a.getCode()).orElseGet(() -> envRepoD.save(new com.homelab.app.domain.Environment(a.getCode())));
    }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = KafkaTestSupport.SECRET;

    @Autowired MessageExecutor executor;
    @Autowired FabriqueDeTest fabrique;
    @Autowired SecretsDeTest secrets;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ConnexionRepository connexionRepository;
    @Autowired JobRepository jobRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;
    @Autowired VariableRepository variableRepository;

    private Environment app;
    private Production production;

    @BeforeEach
    void preparer() {
        fabrique.reinitialiser();
        secrets.lectures.set(0);
        int n = SEQ.incrementAndGet();
        Environment a = new Environment();
        a.setCode("MSG" + n + "_" + System.nanoTime());
        app = environmentRepository.save(a);
        Chain c = new Chain();
        c.setEnvironment(environnementD());
        c.setName("chaine-msg-" + n);
        c = chainRepository.save(c);
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(LocalDate.of(2026, 11, 9));
        p.setStatus(ProductionStatus.RUNNING);
        p.setStartedAt(Instant.now());
        production = productionRepository.save(p);
        connexionPlaintext("kafka");
    }

    private Connexion connexionPlaintext(String nom) {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName(nom);
        c.setType(ConnexionType.KAFKA);
        c.setHost("kafka.homelab.local");
        c.setPort(9092);
        c.setOptions("{\"securityProtocol\":\"PLAINTEXT\"}");
        return connexionRepository.save(c);
    }

    private Connexion connexionSasl(String nom, String secretRef) {
        Connexion c = new Connexion();
        c.setEnvironment(environnementD());
        c.setName(nom);
        c.setType(ConnexionType.KAFKA);
        c.setHost("kafka.homelab.local");
        c.setPort(9093);
        c.setUsername("scheduler");
        c.setSecretRef(secretRef);
        c.setOptions("{\"securityProtocol\":\"SASL_PLAINTEXT\",\"saslMechanism\":\"SCRAM-SHA-512\"}");
        return connexionRepository.save(c);
    }

    private void variable(String nom, String valeur, boolean secrete) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(production.getChain().getId());
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secrete);
        variableRepository.save(v);
    }

    private static String payload(Map<String, Object> champs) throws Exception {
        return MAPPER.writeValueAsString(champs);
    }

    private static Map<String, Object> message(String topic, Object valeur) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connexion", "kafka");
        m.put("topic", topic);
        m.put("value", valeur);
        return m;
    }

    private Run demarrer(String payload, int timeoutSeconds) {
        Job job = new Job();
        job.setChainId(JobsDeTest.chaineDe(chainRepository, app));
        job.setName("msg-" + SEQ.incrementAndGet());
        job.setType(JobType.MESSAGE);
        job.setTaskPayload(payload);
        job.setTimeoutSeconds(timeoutSeconds);
        job = jobRepository.save(job);
        Run r = new Run();
        r.setProduction(production);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        r.setScheduledAt(Instant.now());
        r = runRepository.save(r);
        executor.dispatch(r);
        return r;
    }

    private Run lancer(String payload) throws Exception {
        return attendre(demarrer(payload, 30));
    }

    private Run attendre(Run r) throws Exception {
        for (int i = 0; i < 300; i++) {
            Run relu = runRepository.findById(r.getId()).orElseThrow();
            if (relu.getStatus() == RunStatus.DONE_OK || relu.getStatus() == RunStatus.DONE_KO) {
                return relu;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Le run n'a pas abouti : " + runRepository.findById(r.getId()).orElseThrow().getStatus());
    }

    /** Attend que le producteur simulé ait reçu l'enregistrement (l'envoi est alors en attente d'acquittement). */
    private MockProducer<String, String> attendreEnvoi() throws Exception {
        for (int i = 0; i < 200; i++) {
            if (!fabrique.producteurs.isEmpty() && fabrique.producteurs.get(0).history().size() == 1) {
                return fabrique.producteurs.get(0);
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Aucun envoi observé");
    }

    // ---- succès ----

    @Test
    void publieTopicCleValeurEtEnTetes() throws Exception {
        Map<String, Object> m = message("commandes", "{\"id\":1}");
        m.put("key", "client-42");
        m.put("headers", Map.of("source", "app0000", "version", 2));
        Run r = lancer(payload(m));

        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(fabrique.producteurs).hasSize(1);
        MockProducer<String, String> producteur = fabrique.producteurs.get(0);
        assertThat(producteur.history()).hasSize(1);
        ProducerRecord<String, String> enregistrement = producteur.history().get(0);
        assertThat(enregistrement.topic()).isEqualTo("commandes");
        assertThat(enregistrement.key()).isEqualTo("client-42");
        assertThat(enregistrement.value()).isEqualTo("{\"id\":1}");
        assertThat(new String(enregistrement.headers().lastHeader("source").value(), StandardCharsets.UTF_8))
                .isEqualTo("app0000");
        assertThat(new String(enregistrement.headers().lastHeader("version").value(), StandardCharsets.UTF_8))
                .isEqualTo("2");
        assertThat(producteur.closed()).isTrue();
        assertThat(r.getExitCode()).isZero();
    }

    @Test
    void sortieDuRunNommeTopicPartitionEtOffsetSansLeContenu() throws Exception {
        Run r = lancer(payload(message("commandes", "contenu-confidentiel-du-message")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getDetails()).contains("topic=commandes").contains("partition=").contains("offset=")
                .doesNotContain("contenu-confidentiel");
        assertThat(String.valueOf(r.getOutputRef())).doesNotContain("contenu-confidentiel");
    }

    @Test
    void valeurJsonObjetPublieeEnJsonCompact() throws Exception {
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("a", 1);
        corps.put("b", java.util.List.of("x", "y"));
        Run r = lancer(payload(message("evenements", corps)));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(fabrique.producteurs.get(0).history().get(0).value()).isEqualTo("{\"a\":1,\"b\":[\"x\",\"y\"]}");
    }

    @Test
    void configurationDuProducteurAcquittementIdempotenceEtDelais() throws Exception {
        Run r = attendre(demarrer(payload(message("t", "v")), 45));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        Map<String, Object> cfg = fabrique.configurations.get(0);
        assertThat(cfg).containsEntry("bootstrap.servers", "kafka.homelab.local:9092")
                .containsEntry("security.protocol", "PLAINTEXT")
                .containsEntry("acks", "all")
                .containsEntry("enable.idempotence", true)
                .containsEntry("max.block.ms", 45_000)
                .containsEntry("delivery.timeout.ms", 45_000)
                .containsEntry("request.timeout.ms", 30_000)
                .containsEntry("linger.ms", 0);
        assertThat(cfg.get("client.id")).asString().startsWith("app0000-run-");
    }

    // ---- variables ----

    @Test
    void variableRendueDansLaCleEtLaValeur() throws Exception {
        variable("CLIENT", "ACME \"SA\"", false);
        // valeur JSON en OBJET (et non en texte JSON) : l'échappement des variables est alors celui de JSON
        Map<String, Object> corps = new LinkedHashMap<>();
        corps.put("date", "{{DATE_PRODUCTION}}");
        corps.put("client", "{{CLIENT}}");
        Map<String, Object> m = message("commandes", corps);
        m.put("key", "{{CLIENT}}-{{DATE_PRODUCTION}}");
        Run r = lancer(payload(m));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        ProducerRecord<String, String> e = fabrique.producteurs.get(0).history().get(0);
        assertThat(e.key()).isEqualTo("ACME \"SA\"-2026-11-09");
        assertThat(e.value()).isEqualTo("{\"date\":\"2026-11-09\",\"client\":\"ACME \\\"SA\\\"\"}");
    }

    @Test
    void variableInconnueEchoueProprementSansRienOuvrir() throws Exception {
        Run r = lancer(payload(message("commandes", "{{INCONNUE}}")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("INCONNUE");
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void variableSecreteRefuseeDansLeMessage() throws Exception {
        variable("TOKEN_API", "valeur-secrete-de-variable", true);
        Run r = lancer(payload(message("commandes", "{\"t\":\"{{TOKEN_API}}\"}")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("TOKEN_API").contains("secrète")
                .doesNotContain("valeur-secrete-de-variable");
        assertThat(fabrique.configurations).isEmpty(); // rien n'est ouvert ni envoyé
    }

    @Test
    void variableSecreteRefuseeDansLaCleEtLesEnTetes() throws Exception {
        variable("TOKEN_API", "valeur-secrete-de-variable", true);
        Map<String, Object> cle = message("commandes", "x");
        cle.put("key", "{{TOKEN_API}}");
        assertThat(lancer(payload(cle)).getStatus()).isEqualTo(RunStatus.DONE_KO);
        Map<String, Object> entete = message("commandes", "x");
        entete.put("headers", Map.of("auth", "Bearer {{TOKEN_API}}"));
        assertThat(lancer(payload(entete)).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void valeurDUnSecretRecopieeEnDurRefusee() throws Exception {
        variable("TOKEN_API", "valeur-secrete-de-variable", true);
        Run r = lancer(payload(message("commandes", "bonjour valeur-secrete-de-variable")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("secret").doesNotContain("valeur-secrete-de-variable");
        assertThat(fabrique.producteurs).isEmpty();
    }

    @Test
    void variableNonSecreteQuiContientUnSecretRefusee() throws Exception {
        variable("TOKEN_API", "valeur-secrete-de-variable", true);
        variable("ENTETE", "Bearer valeur-secrete-de-variable", false);
        Run r = lancer(payload(message("commandes", "{{ENTETE}}")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).doesNotContain("valeur-secrete-de-variable");
        assertThat(fabrique.producteurs).isEmpty();
    }

    @Test
    void motDePasseSaslRecopieDansLeMessageRefuse() throws Exception {
        connexionSasl("kafka-sasl", app.getCode() + "-kpwd");
        Map<String, Object> m = message("commandes", "mot de passe : " + SECRET);
        m.put("connexion", "kafka-sasl");
        Run r = lancer(payload(m));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).doesNotContain(SECRET);
        assertThat(fabrique.producteurs).isEmpty();
    }

    // ---- connexion et secret ----

    @Test
    void secretDUneAutreApplicationRefuseSansLireLeSecret() throws Exception {
        connexionSasl("kafka-sasl", "AUTRE-kpwd");
        Map<String, Object> m = message("commandes", "v");
        m.put("connexion", "kafka-sasl");
        Run r = lancer(payload(m));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("hors de l'environnement");
        assertThat(secrets.lectures.get()).isZero();
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void connexionSaslLitLeSecretEtConstruitLaConfigurationJaas() throws Exception {
        connexionSasl("kafka-sasl", app.getCode() + "-kpwd");
        Map<String, Object> m = message("commandes", "v");
        m.put("connexion", "kafka-sasl");
        Run r = lancer(payload(m));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        Map<String, Object> cfg = fabrique.configurations.get(0);
        assertThat(cfg).containsEntry("security.protocol", "SASL_PLAINTEXT")
                .containsEntry("sasl.mechanism", "SCRAM-SHA-512");
        assertThat((String) cfg.get("sasl.jaas.config")).contains("ScramLoginModule")
                .contains("username=\"scheduler\"").contains("password=\"" + SECRET + "\"");
        assertThat(String.valueOf(r.getDetails()) + r.getOutputRef()).doesNotContain(SECRET);
    }

    @Test
    void connexionIntrouvableOuDAutreTypeEchoue() throws Exception {
        Map<String, Object> inconnue = message("commandes", "v");
        inconnue.put("connexion", "absente");
        Run r = lancer(payload(inconnue));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("absente");

        Connexion jdbc = new Connexion();
        jdbc.setEnvironment(environnementD());
        jdbc.setName("base");
        jdbc.setType(ConnexionType.JDBC);
        jdbc.setOptions("{\"url\":\"jdbc:h2:mem:x\"}");
        connexionRepository.save(jdbc);
        Map<String, Object> autre = message("commandes", "v");
        autre.put("connexion", "base");
        Run r2 = lancer(payload(autre));
        assertThat(r2.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r2.getDetails()).contains("n'est pas de type KAFKA");
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void connexionAuxOptionsDangereusesCreeeHorsApiRefusee() throws Exception {
        Connexion c = connexionPlaintext("piegee");
        c.setOptions("{\"securityProtocol\":\"PLAINTEXT\",\"sasl.jaas.config\":\"x\"}");
        connexionRepository.save(c);
        Map<String, Object> m = message("commandes", "v");
        m.put("connexion", "piegee");
        Run r = lancer(payload(m));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("sasl.jaas.config");
        assertThat(fabrique.configurations).isEmpty();
    }

    // ---- payload ----

    @Test
    void topicInvalideEchouePropre() throws Exception {
        for (String topic : new String[]{"mon topic!", "..", ".", "", "a/b", "x".repeat(250)}) {
            Run r = lancer(payload(message(topic, "v")));
            assertThat(r.getStatus()).as(topic).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getDetails()).as(topic).containsIgnoringCase("topic");
        }
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void payloadInvalideOuIncompletEchouePropre() throws Exception {
        for (String payload : new String[]{"pas du json", "[]", "{}", "{\"connexion\":\"kafka\"}",
                "{\"connexion\":\"kafka\",\"topic\":\"t\"}", "{\"topic\":\"t\",\"value\":\"v\"}",
                "{\"connexion\":\"kafka\",\"topic\":\"t\",\"value\":null}"}) {
            Run r = lancer(payload);
            assertThat(r.getStatus()).as(payload).isEqualTo(RunStatus.DONE_KO);
            assertThat(r.getDetails()).as(payload).contains("Payload MESSAGE invalide");
        }
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void enTetesInvalidesRefuses() throws Exception {
        Map<String, Object> nom = message("t", "v");
        nom.put("headers", Map.of("nom invalide", "x"));
        assertThat(lancer(payload(nom)).getStatus()).isEqualTo(RunStatus.DONE_KO);
        Map<String, Object> objet = message("t", "v");
        objet.put("headers", Map.of("k", Map.of("a", 1)));
        assertThat(lancer(payload(objet)).getStatus()).isEqualTo(RunStatus.DONE_KO);
        Map<String, Object> trop = new LinkedHashMap<>();
        for (int i = 0; i < 51; i++) {
            trop.put("h" + i, "x");
        }
        Map<String, Object> beaucoup = message("t", "v");
        beaucoup.put("headers", trop);
        assertThat(lancer(payload(beaucoup)).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fabrique.configurations).isEmpty();
    }

    @Test
    void messageTropGrosRefuseAvantToutEnvoi() throws Exception {
        Run r = lancer(payload(message("t", "x".repeat(1_000_001))));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("dépasse");
        assertThat(fabrique.configurations).isEmpty();
        // la taille s'entend en octets UTF-8 : 400 000 caractères de 3 octets
        Run r2 = lancer(payload(message("t", "€".repeat(400_000))));
        assertThat(r2.getStatus()).isEqualTo(RunStatus.DONE_KO);
        // à la limite : accepté
        Run r3 = lancer(payload(message("t", "x".repeat(900_000))));
        assertThat(r3.getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    // ---- échecs d'envoi, délai, abort ----

    @Test
    void echecDEnvoiSansSecretDansLeMessage() throws Exception {
        connexionSasl("kafka-sasl", app.getCode() + "-kpwd");
        fabrique.autoComplete = false;
        Map<String, Object> m = message("commandes", "v");
        m.put("connexion", "kafka-sasl");
        Run r = demarrer(payload(m), 30);
        MockProducer<String, String> producteur = attendreEnvoi();
        // un message d'erreur de pilote peut reprendre la configuration, donc le mot de passe
        producteur.errorNext(new KafkaException("Authentification refusée pour scheduler/" + SECRET));
        Run fin = attendre(r);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fin.getDetails()).contains("Authentification refusée").doesNotContain(SECRET);
        assertThat(producteur.closed()).isTrue();
    }

    @Test
    void formeEchappeeDuMotDePasseAussiMasquee() throws Exception {
        connexionSasl("kafka-sasl", app.getCode() + "-kspecial");
        fabrique.autoComplete = false;
        Map<String, Object> m = message("commandes", "v");
        m.put("connexion", "kafka-sasl");
        Run r = demarrer(payload(m), 30);
        MockProducer<String, String> producteur = attendreEnvoi();
        String brut = KafkaTestSupport.SECRET_SPECIAL;
        String jaas = brut.replace("\\", "\\\\").replace("\"", "\\\"");
        producteur.errorNext(new KafkaException("JAAS invalide : password=\"" + jaas + "\" (brut " + brut + ")"));
        Run fin = attendre(r);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fin.getDetails()).contains("JAAS invalide").doesNotContain("w;rd");
    }

    @Test
    void echecSynchroneDeLEnvoiOuDeLaCreation() throws Exception {
        fabrique.echecALaCreation = new KafkaException("Failed to construct kafka producer");
        Run r = lancer(payload(message("t", "v")));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Failed to construct kafka producer");

        fabrique.reinitialiser();
        fabrique.autoComplete = false;
        Run r2 = demarrer(payload(message("t", "v")), 30);
        attendreEnvoi().errorNext(new TimeoutException("Topic t not present in metadata after 1000 ms."));
        Run fin = attendre(r2);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fin.getDetails()).contains("not present in metadata");
    }

    @Test
    void delaiDepasseFermeLeProducteurEtEchoue() throws Exception {
        fabrique.autoComplete = false; // l'acquittement n'arrive jamais
        Run r = attendre(demarrer(payload(message("t", "v")), 1));
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Délai dépassé (1 s)");
        assertThat(fabrique.producteurs.get(0).closed()).isTrue();
        assertThat(fabrique.configurations.get(0)).containsEntry("max.block.ms", 1000)
                .containsEntry("delivery.timeout.ms", 1000);
    }

    @Test
    void abortFermeLeProducteurEtEchoue() throws Exception {
        fabrique.autoComplete = false;
        Run r = demarrer(payload(message("t", "v")), 60);
        MockProducer<String, String> producteur = attendreEnvoi();
        assertThat(executor.abort(r)).isTrue();
        Run fin = attendre(r);
        assertThat(fin.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(fin.getDetails()).contains("Run annulé");
        assertThat(producteur.closed()).isTrue();
    }

    @Test
    void abortDUnRunInconnuNeFaitRien() {
        Run inconnu = new Run();
        assertThat(executor.abort(inconnu)).isFalse();
    }

    @Test
    void jobMessageSansPayloadNeLanceRien() throws Exception {
        Run r = lancer("");
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(r.getDetails()).contains("Payload MESSAGE invalide");
    }
}
