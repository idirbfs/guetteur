package com.homelab.app.agent;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Métriques du réveil de la remise des runs aux agents (Prometheus). Elles disent QUI déclenche chaque remise
 * (événement d'un run, signal d'agent, relecture « filet ») et combien de runs chacun a réellement remis : si
 * {@code signal_run} ne remet jamais rien, le réveil par l'outbox ne fonctionne pas.
 */
@Component
public class MetriquesRemise {

    /** Valeurs de l'étiquette {@code declencheur}. */
    public static final String SIGNAL_RUN = "signal_run";
    public static final String SIGNAL_AGENT = "signal_agent";
    public static final String RELECTURE = "relecture";
    /** Réveil local programmé à l'instant d'un créneau anticipé (sans passer par l'outbox). */
    public static final String A_L_HEURE = "a_l_heure";

    /** Valeurs de l'étiquette {@code resultat} de {@code scheduler_agent_lancer_prepares_total}. */
    public static final String UTILISE = "utilise";
    public static final String PERIME = "perime";
    public static final String INVALIDE = "invalide";

    /** Valeurs de l'étiquette {@code raison} de {@code scheduler_agent_signal_run_ignore_total}. */
    public static final String AUCUN_AGENT_ICI = "aucun_agent_ici";
    public static final String COALESCE = "coalesce";
    public static final String ARRET = "arret";
    public static final String PAS_AGENT = "pas_agent";
    public static final String AGENT_AILLEURS = "agent_ailleurs";

    private final MeterRegistry registry;
    private final Map<String, Counter> declenchees = new ConcurrentHashMap<>();
    private final Map<String, Counter> remis = new ConcurrentHashMap<>();
    private final Map<String, Counter> ignores = new ConcurrentHashMap<>();
    private final Map<String, Counter> prepares = new ConcurrentHashMap<>();

    public MetriquesRemise(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Un appel de {@code remettre} pour cette origine. */
    public void remiseDeclenchee(String declencheur) {
        declenchees.computeIfAbsent(declencheur, d -> Counter.builder("scheduler_agent_remise_declenchee_total")
                .description("Appels de la remise des runs aux agents, par déclencheur")
                .tag("declencheur", d).register(registry)).increment();
    }

    /** Runs effectivement remis (LANCER envoyés) par cette origine. */
    public void runsRemis(String declencheur, int nombre) {
        Counter c = remis.computeIfAbsent(declencheur, d -> Counter.builder("scheduler_agent_runs_remis_total")
                .description("Runs remis à un agent, par déclencheur de la remise")
                .tag("declencheur", d).register(registry));
        if (nombre > 0) {
            c.increment(nombre);
        }
    }

    /** Un réveil par événement de run écarté, avec sa raison. */
    public void signalRunIgnore(String raison) {
        ignores.computeIfAbsent(raison, r -> Counter.builder("scheduler_agent_signal_run_ignore_total")
                .description("Événements de run qui n'ont pas déclenché de remise, par raison")
                .tag("raison", r).register(registry)).increment();
    }

    /** Sort d'un LANCER préparé à l'avance : utilisé à la remise, périmé (durée de vie) ou invalidé (contenu changé). */
    public void lancerPrepare(String resultat) {
        prepares.computeIfAbsent(resultat, r -> Counter.builder("scheduler_agent_lancer_prepares_total")
                .description("LANCER préparés avant leur créneau, par sort (utilise, perime, invalide)")
                .tag("resultat", r).register(registry)).increment();
    }
}
