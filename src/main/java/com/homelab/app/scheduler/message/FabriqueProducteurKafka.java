package com.homelab.app.scheduler.message;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Producteur Kafka réel : clés et valeurs en chaînes UTF-8. */
@Component
@ConditionalOnProperty(name = "scheduler.message.enabled", havingValue = "true")
public class FabriqueProducteurKafka implements FabriqueProducteur {

    @Override
    public Producer<String, String> creer(Map<String, Object> configuration) {
        return new KafkaProducer<>(configuration, new StringSerializer(), new StringSerializer());
    }
}
