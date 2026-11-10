package com.homelab.app.scheduler.message;

import org.apache.kafka.clients.producer.Producer;

import java.util.Map;

/**
 * Crée le producteur Kafka d'un run. Indirection pour les tests : un {@code MockProducer} remplace le vrai
 * client, sans broker. Le producteur est propre à un run et fermé par l'exécuteur.
 */
public interface FabriqueProducteur {

    /** @param configuration propriétés du client (peut contenir un mot de passe SASL : ne jamais la journaliser) */
    Producer<String, String> creer(Map<String, Object> configuration);
}
