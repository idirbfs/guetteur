package com.homelab.app.scheduler;

import com.homelab.app.domain.Ressource;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.repository.RunRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Métriques des ressources : jetons utilisés par ressource (jauge lue en base au scrape, donc exacte sur toute réplique),
 * runs en attente d'une ressource, acquisitions et refus. Les jauges sont enregistrées au démarrage, à la création d'une
 * ressource et à chaque balayage du tick.
 */
@Component
public class MetriquesRessources {

    private final MeterRegistry registry;
    private final RessourceRepository ressources;
    private final RessourceJetonRepository jetons;
    private final Set<Long> enregistrees = ConcurrentHashMap.newKeySet();
    private final Counter acquisitions;

    public MetriquesRessources(MeterRegistry registry, @Lazy RessourceRepository ressources,
                               @Lazy RessourceJetonRepository jetons, @Lazy RunRepository runs) {
        this.registry = registry;
        this.ressources = ressources;
        this.jetons = jetons;
        this.acquisitions = Counter.builder("scheduler_ressource_acquisitions_total")
                .description("Acquisitions de jetons réussies (une par run lancé avec ressources)").register(registry);
        Gauge.builder("scheduler_ressource_attente_runs", runs, RunRepository::compterEnAttenteDeRessource)
                .description("Runs PENDING en attente d'une ressource").register(registry);
    }

    public void acquisition() {
        acquisitions.increment();
    }

    public void refus(String ressource) {
        Counter.builder("scheduler_ressource_refus_total")
                .description("Acquisitions refusées faute de jetons disponibles")
                .tag("ressource", ressource).register(registry).increment();
    }

    /** Enregistre la jauge d'occupation de chaque ressource encore inconnue (idempotent). */
    public void synchroniser() {
        for (Ressource r : ressources.findAll()) {
            enregistrer(r);
        }
    }

    public void enregistrer(Ressource r) {
        if (!enregistrees.add(r.getId())) {
            return;
        }
        Long id = r.getId();
        Gauge.builder("scheduler_ressource_jetons_utilises", jetons, j -> j.utilise(id))
                .description("Jetons utilisés d'une ressource")
                .tag("ressource", r.getName())
                .tag("environnement", r.getEnvironment() == null ? "" : r.getEnvironment().getCode())
                .register(registry);
    }

    /** Retire la jauge d'une ressource supprimée. */
    public void retirer(Ressource r) {
        if (enregistrees.remove(r.getId())) {
            registry.find("scheduler_ressource_jetons_utilises").tag("ressource", r.getName()).meters()
                    .forEach(registry::remove);
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void auDemarrage() {
        try {
            synchroniser();
        } catch (RuntimeException e) {
            // base indisponible au démarrage : les jauges seront enregistrées au prochain balayage
        }
    }
}
