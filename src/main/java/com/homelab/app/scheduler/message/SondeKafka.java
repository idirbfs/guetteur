package com.homelab.app.scheduler.message;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Interroge un cluster Kafka pour le test d'une connexion (métadonnées et topics). Indirection pour les tests,
 * qui ne disposent d'aucun broker.
 */
public interface SondeKafka {

    /** Ce que la sonde a vu du cluster : nombre de brokers et noms des topics non internes (triés). */
    record Cluster(int brokers, List<String> topics) {
    }

    /**
     * @param configuration propriétés du client (peut contenir un mot de passe SASL : ne jamais la journaliser)
     * @param delai         délai maximal de chaque appel
     * @throws Exception cluster injoignable, authentification refusée, délai dépassé…
     */
    Cluster sonder(Map<String, Object> configuration, Duration delai) throws Exception;
}
