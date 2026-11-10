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

    private final MeterRegistry registry;
    private final AtomicInteger clients = new AtomicInteger();
    private final Counter emis;
    private final Counter envoyees;
    private final Map<String, Counter> perdus = new ConcurrentHashMap<>();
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
        for (String raison : new String[]{FILE, RESOLUTION, CLIENT_LENT, ENVOI, OUTBOX}) {
            perdu(raison);
        }
    }

    private Counter perdu(String raison) {
        return perdus.computeIfAbsent(raison, r -> Counter.builder("scheduler_realtime_events_lost_total")
                .description("Événements ou trames perdus, par raison")
                .tag("raison", r)
                .register(registry));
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

    public int clients() {
        return clients.get();
    }
}
