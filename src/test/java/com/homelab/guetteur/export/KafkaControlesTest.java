package com.homelab.guetteur.export;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Traitement.Transition;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class KafkaControlesTest {

    @TempDir
    Path configuration;

    private Donnees donnees;
    private MockProducer<String, String> producteur;
    private KafkaControles kafka;

    @BeforeEach
    void preparer() throws IOException {
        Files.writeString(configuration.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define host {
                    host_name alpha
                    check_command c
                }
                define service {
                    host_name alpha
                    service_description Charge
                    check_command c
                    max_check_attempts 3
                }
                """);
        donnees = new Donnees(ChargeurConfiguration.charger(configuration));
        producteur = new MockProducer<>(true, null, new StringSerializer(), new StringSerializer());
        kafka = new KafkaControles(producteur, "guetteur.controles", 1, () -> 1_800_000_000L, Runnable::run);
    }

    private void resultat(int etatAvant, int dernierHard, int etat, int type, int essai, String texte) {
        var cible = donnees.trouver("alpha", "Charge").orElseThrow();
        cible.ligne().maj(Map.of("perf_data", "load1=1", "execution_time", 0.5, "max_check_attempts", 3));
        kafka.apres(cible, new Transition(true, etatAvant, 1, etat, type, essai, dernierHard, texte));
    }

    @Test
    void unControleEstPublieEnJsonSurLeTopicAvecLaCleHoteService() {
        resultat(0, 0, 0, 1, 1, "OK - charge 1");
        assertEquals(1, producteur.history().size());
        var message = producteur.history().get(0);
        assertEquals("guetteur.controles", message.topic());
        assertEquals("alpha/Charge", message.key());
        var json = JsonMapper.shared().readTree(message.value());
        assertEquals("2027-01-15T08:00:00Z", json.get("horodatage").asString());
        assertEquals("alpha", json.get("hote").asString());
        assertEquals("Charge", json.get("service").asString());
        assertEquals("OK", json.get("etat").asString());
        assertEquals("HARD", json.get("type_etat").asString());
        assertEquals("1/3", json.get("tentative").asString());
        assertEquals("CONTROLE", json.get("evenement").asString());
        assertEquals("OK - charge 1", json.get("sortie").asString());
        assertEquals("load1=1", json.get("mesures").asString());
        assertEquals(0.5, json.get("duree_controle_s").asDouble());
        assertEquals(1, json.get("replica").asInt());
    }

    @Test
    void lesEvenementsSontLesMemesQueDansLeJournalCsv() {
        resultat(2, 0, 2, 1, 3, "CRITICAL - 3");
        resultat(2, 2, 0, 1, 1, "OK - revenu");
        resultat(0, 0, 2, 0, 1, "CRITICAL - 1");
        var evenements = producteur.history().stream()
                .map(m -> JsonMapper.shared().readTree(m.value()).get("evenement").asString()).toList();
        assertEquals(java.util.List.of("ALARME", "CONTRE_ALARME", "CONTROLE"), evenements);
    }

    @Test
    void unHoteSePublieAvecUnServiceVideEtUneCleSansService() {
        var hote = donnees.trouver("alpha", null).orElseThrow();
        hote.ligne().maj(Map.of("max_check_attempts", 3));
        kafka.apres(hote, new Transition(true, 0, 1, 1, 1, 3, 0, "DOWN - muet"));
        var message = producteur.history().get(0);
        assertEquals("alpha/", message.key());
        var json = JsonMapper.shared().readTree(message.value());
        assertEquals("", json.get("service").asString());
        assertEquals("DOWN", json.get("etat").asString());
    }

    @Test
    void uneFileSatureeCompteLesMessagesPerdusSansLeverDException() {
        kafka = new KafkaControles(producteur, "t", 0, () -> 0L, tache -> {
            throw new RejectedExecutionException("pleine");
        });
        resultat(0, 0, 0, 1, 1, "x");
        resultat(0, 0, 0, 1, 1, "y");
        assertEquals(2, kafka.perdus());
        assertTrue(producteur.history().isEmpty());
    }

    @Test
    void uneErreurDEnvoiCompteLeMessageCommePerduSansLeverDException() {
        producteur = new MockProducer<>(false, null, new StringSerializer(), new StringSerializer());
        kafka = new KafkaControles(producteur, "t", 0, () -> 0L, Runnable::run);
        resultat(0, 0, 0, 1, 1, "x");
        producteur.errorNext(new RuntimeException("broker absent"));
        assertEquals(1, kafka.perdus());
    }

    @Test
    void unProducteurImpossibleACreerNeFaitPasEchouerEtEstReessayeApresUnDelai() {
        var millis = new java.util.concurrent.atomic.AtomicLong(1_000_000);
        var appels = new java.util.concurrent.atomic.AtomicInteger();
        kafka = new KafkaControles(() -> {
            if (appels.incrementAndGet() == 1) {
                throw new org.apache.kafka.common.KafkaException("No resolvable bootstrap urls");
            }
            return producteur;
        }, "t", 0, () -> 0L, Runnable::run, millis::get);
        resultat(0, 0, 0, 1, 1, "un");
        assertEquals(1, kafka.perdus());
        resultat(0, 0, 0, 1, 1, "deux");
        assertEquals(1, appels.get(), "pas de nouvel essai avant le délai");
        assertEquals(2, kafka.perdus());
        millis.addAndGet(31_000);
        resultat(0, 0, 0, 1, 1, "trois");
        assertEquals(2, appels.get());
        assertEquals(1, producteur.history().size());
        assertEquals(2, kafka.perdus());
    }

    @Test
    void uneErreurDeChargementDeClasseNeTuePasLeFilDEnvoiEtCompteLeMessagePerdu() {
        kafka = new KafkaControles(() -> {
            throw new NoClassDefFoundError("Could not initialize class org.apache.kafka.clients.producer.ProducerConfig");
        }, "t", 0, () -> 0L, Runnable::run, System::currentTimeMillis);
        resultat(0, 0, 0, 1, 1, "un");
        assertEquals(1, kafka.perdus());
    }

    @Test
    void laFermetureSansProducteurCreeNeLeveRien() {
        var jamais = new KafkaControles(() -> {
            throw new org.apache.kafka.common.KafkaException("absent");
        }, "t", 0, () -> 0L, Runnable::run, () -> 0L);
        jamais.close();
    }

    @Test
    void laFermetureVideLeProducteur() {
        kafka.close();
        assertTrue(producteur.closed());
    }
}
