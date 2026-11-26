package com.homelab.app;

import com.homelab.app.scheduler.message.FabriqueProducteur;
import com.homelab.app.scheduler.message.SondeKafka;
import com.homelab.app.scheduler.secrets.SecretIntrouvableException;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Doubles de test Kafka partagés : un seul contexte Spring pour les classes qui les importent. */
final class KafkaTestSupport {

    /** Mot de passe SASL des connexions de test : doit rester absent de tout ce qui est conservé ou renvoyé. */
    static final String SECRET = "kafka-tr0p-secret";

    /** Mot de passe à caractères spéciaux (guillemet, antislash) : sa forme échappée JAAS doit aussi être masquée. */
    static final String SECRET_SPECIAL = "pa\"ss\\w;rd";

    private KafkaTestSupport() {
    }

    /** Fabrique de producteurs de test : un {@link MockProducer} par appel, configuration conservée. */
    static class FabriqueDeTest implements FabriqueProducteur {
        volatile boolean autoComplete = true;
        volatile RuntimeException echecALaCreation;
        final List<Map<String, Object>> configurations = new CopyOnWriteArrayList<>();
        final List<MockProducer<String, String>> producteurs = new CopyOnWriteArrayList<>();

        @Override
        public Producer<String, String> creer(Map<String, Object> configuration) {
            configurations.add(Map.copyOf(configuration));
            if (echecALaCreation != null) {
                throw echecALaCreation;
            }
            MockProducer<String, String> producteur =
                    new MockProducer<>(autoComplete, null, new StringSerializer(), new StringSerializer());
            producteurs.add(producteur);
            return producteur;
        }

        void reinitialiser() {
            autoComplete = true;
            echecALaCreation = null;
            configurations.clear();
            producteurs.clear();
        }
    }

    /**
     * Secrets de test : une référence finissant par {@code -kpwd} vaut {@link #SECRET}, par {@code -kspecial}
     * {@link #SECRET_SPECIAL} ; les lectures sont comptées.
     */
    static class SecretsDeTest implements SecretProvider {
        final AtomicInteger lectures = new AtomicInteger();

        @Override
        public String resolve(String ref) {
            lectures.incrementAndGet();
            if (ref != null && ref.endsWith("-kpwd")) {
                return SECRET;
            }
            if (ref != null && ref.endsWith("-kspecial")) {
                return SECRET_SPECIAL;
            }
            throw new SecretIntrouvableException(ref);
        }
    }

    /** Sonde de test : renvoie {@code resultat} ou lève {@code erreur}, et conserve les configurations reçues. */
    static class SondeDeTest implements SondeKafka {
        volatile Cluster resultat = new Cluster(1, List.of());
        volatile Exception erreur;
        final List<Map<String, Object>> configurations = new CopyOnWriteArrayList<>();

        @Override
        public Cluster sonder(Map<String, Object> configuration, Duration delai) throws Exception {
            configurations.add(Map.copyOf(configuration));
            if (erreur != null) {
                throw erreur;
            }
            return resultat;
        }

        void reinitialiser() {
            resultat = new Cluster(1, List.of());
            erreur = null;
            configurations.clear();
        }
    }

    @TestConfiguration
    static class Doubles {
        @Bean
        @Primary
        FabriqueDeTest fabriqueDeTest() {
            return new FabriqueDeTest();
        }

        @Bean
        @Primary
        SecretsDeTest secretsDeTest() {
            return new SecretsDeTest();
        }

        @Bean
        @Primary
        SondeDeTest sondeDeTest() {
            return new SondeDeTest();
        }
    }
}
