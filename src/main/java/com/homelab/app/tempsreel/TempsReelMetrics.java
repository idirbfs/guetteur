package com.homelab.app.tempsreel;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Métriques du canal temps réel (Prometheus, {@code /actuator/prometheus}). Aucune étiquette ne porte de donnée
 * métier : seulement la raison d'une perte.
 */
@Component
public class TempsReelMetrics {

    /** Raisons de perte (valeurs de l'étiquette {@code raison}). */
    public static final String FILE = "file";
    public static final String RESOLUTION = "resolution";
    public static final String CLIENT_LENT = "client_lent";
    public static final String ENVOI = "envoi";
    public static final String OUTBOX = "outbox";
    /** Lecture du stream des événements (mode moteur redis) en échec. */
    public static final String FLUX = "flux";

    private final MeterRegistry registry;
    private final AtomicInteger clients = new AtomicInteger();
    private final Counter emis;
    private final Counter envoyees;
    private final Map<String, Counter> perdus = new ConcurrentHashMap<>();
    private final Map<String, Counter> sautees = new ConcurrentHashMap<>();
    private final Counter lignesLues;
    private final io.micrometer.core.instrument.DistributionSummary retardLecture;
    /** Conservé : Micrometer ne garde qu'une référence faible vers l'objet d'une jauge. */
    private final AtomicInteger jaugeClients = clients;

    public TempsReelMetrics(MeterRegistry registry) {
        this.registry = registry;
        Gauge.builder("scheduler_realtime_clients_connected", jaugeClients, AtomicInteger::get)
                .description("Clients WebSocket connectés à cette réplique")
                .register(registry);
        this.emis = Counter.builder("scheduler_realtime_events_emitted_total")
                .description("Événements acceptés par le publicateur (après commit)")
                .register(registry);
        this.envoyees = Counter.builder("scheduler_realtime_frames_sent_total")
                .description("Trames déposées dans la file d'envoi d'un client")
                .register(registry);
        this.lignesLues = Counter.builder("scheduler_outbox_lignes_lues_total")
                .description("Lignes de l'outbox temps réel lues venant d'une autre réplique")
                .register(registry);
        this.retardLecture = io.micrometer.core.instrument.DistributionSummary
                .builder("scheduler_outbox_retard_lecture_seconds")
                .description("Retard entre l'écriture d'une ligne d'une autre réplique dans l'outbox et sa lecture, en secondes")
                .baseUnit("seconds")
                .serviceLevelObjectives(0.05, 0.1, 0.25, 0.5, 0.75, 1, 1.5, 2, 3, 5, 10, 30)
                .register(registry);
        for (String raison : new String[]{FILE, RESOLUTION, CLIENT_LENT, ENVOI, OUTBOX, FLUX}) {
            perdu(raison);
        }
    }

    private Counter perdu(String raison) {
        return perdus.computeIfAbsent(raison, r -> Counter.builder("scheduler_realtime_events_lost_total")
                .description("Événements ou trames perdus, par raison")
                .tag("raison", r)
                .register(registry));
    }

    /** Une ligne d'une autre réplique lue dans l'outbox, avec son retard (maintenant moins {@code created_at}). */
    public void ligneLue(double retardSecondes) {
        lignesLues.increment();
        retardLecture.record(Math.max(0, retardSecondes));
    }

    /** Sortie anticipée de la lecture de l'outbox ({@code desactive}, {@code sans_client}, {@code sans_filigrane}). */
    public void lectureSautee(String raison) {
        sautees.computeIfAbsent(raison, r -> Counter.builder("scheduler_outbox_lecture_sautee_total")
                .description("Lectures de l'outbox temps réel abandonnées avant la requête, par raison")
                .tag("raison", r).register(registry)).increment();
    }

    public void clientConnecte() {
        clients.incrementAndGet();
    }

    public void clientDeconnecte() {
        clients.decrementAndGet();
    }

    public void evenementEmis() {
        emis.increment();
    }

    public void trameEnvoyee() {
        envoyees.increment();
    }

    public void perte(String raison) {
        perdu(raison).increment();
    }

    public void pertes(String raison, int nombre) {
        if (nombre > 0) {
            perdu(raison).increment(nombre);
        }
    }

    private final Map<String, Counter> relais = new ConcurrentHashMap<>();

    /**
     * Indices envoyés aux autres répliques par le relais Redis (#152) : {@code voie="redis"} publiés sur le canal,
     * {@code voie="repli"} partis par l'outbox faute de Redis.
     */
    public void relais(String voie, int nombre) {
        if (nombre > 0) {
            relais.computeIfAbsent(voie, v -> Counter.builder("scheduler_realtime_relais_total")
                    .description("Indices temps réel envoyés aux autres répliques, par voie (redis ou repli sur l'outbox)")
                    .tag("voie", v).register(registry)).increment(nombre);
        }
    }

    public int clients() {
        return clients.get();
    }
}
