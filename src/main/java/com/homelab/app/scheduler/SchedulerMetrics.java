package com.homelab.app.scheduler;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Métriques du moteur (Prometheus via /actuator/prometheus) :
 * âge du dernier tick, compteurs de dispatch et de terminaisons.
 */
@Component
public class SchedulerMetrics {

    private final MeterRegistry registry;
    private final AtomicLong lastTickEpochMs = new AtomicLong(0);
    private final Counter runsDispatched;
    private final Counter runsAborted;
    private final Counter productionsKo;
    /** conservé : Micrometer garde une weak référence à l'objet de la jauge. */
    private final GaugeAgeLastTick gaugeRef;

    public SchedulerMetrics(MeterRegistry registry) {
        this.registry = registry;
        GaugeAgeLastTick gauge = new GaugeAgeLastTick();
        this.gaugeRef = gauge;
        io.micrometer.core.instrument.Gauge.builder("scheduler_last_tick_seconds_ago", gauge, GaugeAgeLastTick::ageOf)
                .description("Âge du dernier tick du moteur en secondes")
                .register(registry);
        this.runsDispatched = Counter.builder("scheduler_runs_dispatched_total")
                .description("Runs lancés par le moteur")
                .register(registry);
        this.runsAborted = Counter.builder("scheduler_runs_aborted_total")
                .description("Runs terminés par une action opérateur (abort)")
                .register(registry);
        this.productionsKo = Counter.builder("scheduler_productions_ko_total")
                .description("Productions terminées en échec (DONE_KO)")
                .register(registry);
    }

    /** Appelé après chaque tick (dans tickDone). */
    public void tickDone() {
        lastTickEpochMs.set(Instant.now().toEpochMilli());
    }

    /** Run terminé (une fin par run) : débit des fins par type de job et statut, à rapprocher des lancements. */
    public void runTermine(String type, String statut) {
        Counter.builder("scheduler_runs_termines_total")
                .description("Runs terminés par type de job et statut final")
                .tags("type", type, "statut", statut)
                .register(registry).increment();
    }

    /** Motif d'un créneau cyclique ignoré : limite de productions simultanées de l'application atteinte. */
    public static final String MOTIF_LIMITE = "limite";
    /** Motif d'un créneau cyclique ignoré : contre-pression globale du moteur (#259). */
    public static final String MOTIF_CONTRE_PRESSION = "contre_pression";

    /** Créneau CYCLIC ignoré parce que la chaîne a atteint sa limite de productions actives (motif {@code limite}). */
    public void cycleSaute(String environnement, String chaine) {
        cycleSaute(environnement, chaine, MOTIF_LIMITE);
    }

    /**
     * Créneau d'un déclencheur CYCLIC ignoré : limite de l'application atteinte ({@link #MOTIF_LIMITE}) ou contre-pression du
     * moteur ({@link #MOTIF_CONTRE_PRESSION}). Compté après commit : un lot de déclencheurs annulé puis rejoué un par un
     * ({@code TriggerScheduler}) ne le compte qu'une fois.
     */
    public void cycleSaute(String environnement, String chaine, String motif) {
        Runnable compter = () -> Counter.builder("scheduler_cycles_sautes_total")
                .description("Créneaux cycliques ignorés : limite de l'application atteinte ou contre-pression du moteur")
                .tags("environnement", environnement, "chaine", chaine, "motif", motif)
                .register(registry).increment();
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            compter.run();
                        }
                    });
        } else {
            compter.run();
        }
    }

    /** Production créée en avance de son créneau (création anticipée). */
    public void productionAnticipee() {
        Counter.builder("scheduler_productions_anticipees_total")
                .description("Productions créées avant l'instant de leur créneau (scheduler.creneaux.anticipation-ms)")
                .register(registry).increment();
    }

    /** Productions anticipées supprimées parce que la conception de leur chaîne a changé avant leur créneau. */
    public void anticipeesAnnulees(int nombre) {
        Counter.builder("scheduler_productions_anticipees_annulees_total")
                .description("Productions anticipées annulées (conception de la chaîne modifiée avant le créneau)")
                .register(registry).increment(nombre);
    }

    /** Durée d'un passage du moteur : type = complet (tick), rapide (avancement seul) ou creneaux (réveil à l'heure d'un créneau). */
    public void tickDuree(String type, long nanos) {
        io.micrometer.core.instrument.Timer.builder("scheduler_tick_duree")
                .description("Durée d'un passage du moteur par type (complet, rapide, creneaux)")
                .tags("type", type)
                .publishPercentileHistogram()
                .register(registry).record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    /** Un lot de création de productions annulé (interblocage, contrainte...) puis rejoué déclencheur par déclencheur. */
    /** Passage moteur interrompu par le fencing : une autre réplique a pris le lease pendant le passage. */
    public void leasePerdu() {
        Counter.builder("scheduler_lease_perdu_total")
                .description("Passages du moteur interrompus parce qu'une autre réplique a pris le lease (fencing)")
                .register(registry).increment();
    }

    public void creationLotRejoue() {
        Counter.builder("scheduler_creation_lot_rejoue_total")
                .description("Lots de création de productions annulés puis rejoués un par un")
                .register(registry).increment();
    }

    /** Runs pris dans les files de prêts par une réplique (moteur Redis), par type de job. */
    public void moteurPrises(String type, int nombre) {
        Counter.builder("scheduler_moteur_prises_total")
                .description("Runs pris dans les files de prêts par une réplique (moteur Redis)")
                .tags("type", type).register(registry).increment(nombre);
    }

    /** Durée d'une phase du cycle du moteur Redis (entretien, évaluation, prise, total) : où part le temps d'un cycle. */
    public void moteurCycle(String phase, long nanos) {
        io.micrometer.core.instrument.Timer.builder("scheduler_moteur_cycle_seconds")
                .description("Durée des phases du cycle du moteur Redis")
                .publishPercentileHistogram().tags("phase", phase).register(registry)
                .record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    /** Démarrage non acquitté par WAIT : le run est revenu PENDING dans sa file, rien n'a été lancé. */
    public void moteurNonAcquitte() {
        Counter.builder("scheduler_moteur_non_acquittes_total")
                .description("Démarrages non acquittés par WAIT (run remis en file, rien lancé)")
                .register(registry).increment();
    }

    public void runDispatched() {
        runsDispatched.increment();
    }

    public void runAborted() {
        runsAborted.increment();
    }

    public void productionKo() {
        productionsKo.increment();
    }

    private class GaugeAgeLastTick {
        double ageOf() {
            long last = lastTickEpochMs.get();
            if (last == 0) {
                return 0;
            }
            return Math.max(0, (Instant.now().toEpochMilli() - last) / 1000.0);
        }
    }
}
