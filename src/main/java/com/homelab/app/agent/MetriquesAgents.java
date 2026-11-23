package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.RunRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Agents pour Prometheus / Grafana : nombre d'agents par état ({@code scheduler_agents{etat}}, toutes les valeurs de
 * {@link EtatAgent} publiées, zéros compris) et runs RUNNING par agent ({@code scheduler_agent_runs_en_cours{agent}}).
 * Relus en base toutes les {@code scheduler.metriques-ms} (5 s). L'état est celui de {@link AgentService#etat} : il
 * n'est jamais recalculé autrement.
 */
@Component
@ConditionalOnProperty(name = "scheduler.agents.enabled", havingValue = "true", matchIfMissing = true)
public class MetriquesAgents {
    /** Runs AGENT du magasin (mode redis seulement) : ajoutés aux comptes de la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;


    private static final Logger log = LoggerFactory.getLogger(MetriquesAgents.class);

    private final AgentRepository agents;
    private final RunRepository runs;
    private final AgentService service;
    private final MultiGauge parEtat;
    private final MultiGauge runsParAgent;

    public MetriquesAgents(MeterRegistry registry, AgentRepository agents, RunRepository runs, AgentService service) {
        this.agents = agents;
        this.runs = runs;
        this.service = service;
        this.parEtat = MultiGauge.builder("scheduler_agents")
                .description("Agents d'exécution par état")
                .register(registry);
        this.runsParAgent = MultiGauge.builder("scheduler_agent_runs_en_cours")
                .description("Runs RUNNING par agent d'exécution")
                .register(registry);
    }

    @Scheduled(fixedDelayString = "${scheduler.metriques-ms:5000}", initialDelay = 10000)
    public void rafraichir() {
        try {
            Map<Long, Long> enCours = new HashMap<>();
            for (Object[] ligne : runs.compterRunningParAgent()) {
                enCours.put((Long) ligne[0], (Long) ligne[1]);
            }
            String plusHaute = service.plusHauteVersion();
            Map<EtatAgent, Long> comptes = new EnumMap<>(EtatAgent.class);
            List<MultiGauge.Row<?>> lignesRuns = new ArrayList<>();
            for (Agent a : agents.findAll()) {
                long n = enCours.getOrDefault(a.getId(), 0L) + (redis == null ? 0 : redis.enCours(a.getId()));
                comptes.merge(service.etat(a, plusHaute, n), 1L, Long::sum);
                lignesRuns.add(MultiGauge.Row.of(Tags.of("agent", a.getNom()), n));
            }
            List<MultiGauge.Row<?>> lignesEtats = new ArrayList<>();
            for (EtatAgent etat : EtatAgent.values()) {
                lignesEtats.add(MultiGauge.Row.of(Tags.of("etat", etat.name()), comptes.getOrDefault(etat, 0L)));
            }
            parEtat.register(lignesEtats, true);
            runsParAgent.register(lignesRuns, true);
        } catch (RuntimeException e) {
            log.warn("Métriques des agents non rafraîchies : {}", e.getMessage());
        }
    }
}
