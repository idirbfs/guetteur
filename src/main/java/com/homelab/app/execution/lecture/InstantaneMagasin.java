package com.homelab.app.execution.lecture;

import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * Lecture d'ensemble des productions du magasin (mode redis) pour l'écran Exploitation : file des incidents, plan de la journée,
 * historique. Coûteuse (toutes les productions actives et leurs runs) : une seule à la fois par réplique, gardée
 * {@code scheduler.exploitation.incidents-cache-ms} ; vide en mode postgres.
 */
@Component
public class InstantaneMagasin {

    private record Instantane(long expireNs, List<ProductionVue> productions) {
    }

    private final LecteurExecutions lecteur;
    private final SchedulerProperties.Exploitation reglages;
    private final Object verrou = new Object();
    private volatile Instantane instantane;

    public InstantaneMagasin(LecteurExecutions lecteur, SchedulerProperties proprietes) {
        this.lecteur = lecteur;
        this.reglages = proprietes.getExploitation();
    }

    public boolean actif() {
        return lecteur.actif();
    }

    public List<ProductionVue> productions() {
        if (!lecteur.actif()) {
            return List.of();
        }
        long cacheMs = reglages.getIncidentsCacheMs();
        if (cacheMs <= 0) {
            return lecteur.productions(Set.of());
        }
        Instantane i = instantane;
        if (i == null || System.nanoTime() - i.expireNs() >= 0) {
            synchronized (verrou) {
                i = instantane;
                if (i == null || System.nanoTime() - i.expireNs() >= 0) {
                    i = new Instantane(System.nanoTime() + cacheMs * 1_000_000L, lecteur.productions(Set.of()));
                    instantane = i;
                }
            }
        }
        return i.productions();
    }
}
