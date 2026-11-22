package com.homelab.app.scheduler.run;

import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Graphe des dépendances des chaînes (étape, prérequis, condition, prérequis retiré) gardé en mémoire, clé
 * {@code (chaîne, chain.version)} (#158).
 * <p>
 * Toute écriture d'un élément de conception bumpe {@code chain.version} (règle des écrans de conception : publication,
 * restauration, écrans hérités d'étapes et de dépendances). Chaque appel relit donc la version des chaînes demandées
 * (clé primaire, une requête) et ne recharge que les chaînes absentes ou dont la version a changé, en une requête
 * groupée. Sans cela, la lecture groupée des dépendances parcourait {@code chain_dependency} en entier à chaque passe
 * (EXPLAIN en production, ~150 000 lignes, 40 à 360 ms par appel).
 * <p>
 * Course : la version est lue AVANT les dépendances. Une publication validée entre les deux fait mémoriser un graphe
 * plus récent sous l'ancienne version ; l'appel suivant voit la nouvelle version et recharge (lecture en trop, jamais
 * un graphe périmé servi sous une version à jour). Mémoire bornée par {@code scheduler.graphe-cache-max-chaines} :
 * au-delà, le cache est vidé (simple, sans éviction fine) ; 0 = pas de cache (lecture directe à chaque appel).
 */
@Component
public class GrapheDesChaines {

    private record Entree(Long version, List<DependanceLegere> dependances) {
    }

    private final ChainDependencyRepository dependencyRepository;
    private final ChainRepository chainRepository;
    private final int maxChaines;
    private final Map<Long, Entree> cache = new ConcurrentHashMap<>();
    private final AtomicLong lectures = new AtomicLong();

    public GrapheDesChaines(ChainDependencyRepository dependencyRepository, ChainRepository chainRepository,
                            SchedulerProperties properties) {
        this.dependencyRepository = dependencyRepository;
        this.chainRepository = chainRepository;
        this.maxChaines = Math.max(0, properties.getGrapheCacheMaxChaines());
    }

    /** Dépendances de ces chaînes (toutes leurs dépendances, retirées comprises, comme la lecture groupée). */
    public List<DependanceLegere> dependancesDesChaines(Collection<Long> chaineIds) {
        if (chaineIds.isEmpty()) {
            return List.of();
        }
        if (maxChaines == 0) {
            lectures.incrementAndGet();
            return dependencyRepository.dependancesLegeresDesChaines(chaineIds);
        }
        Map<Long, Long> versions = new HashMap<>();
        for (Object[] ligne : chainRepository.versions(chaineIds)) {
            versions.put((Long) ligne[0], (Long) ligne[1]);
        }
        List<DependanceLegere> resultat = new ArrayList<>();
        Set<Long> aCharger = new HashSet<>();
        for (Long id : versions.keySet()) {
            Entree e = cache.get(id);
            if (e != null && e.version().equals(versions.get(id))) {
                resultat.addAll(e.dependances());
            } else {
                aCharger.add(id);
            }
        }
        if (!aCharger.isEmpty()) {
            lectures.incrementAndGet();
            Map<Long, List<DependanceLegere>> lues = new HashMap<>();
            aCharger.forEach(id -> lues.put(id, new ArrayList<>()));
            for (DependanceLegere d : dependencyRepository.dependancesLegeresDesChaines(aCharger)) {
                lues.get(d.chaineId()).add(d);
            }
            if (cache.size() + lues.size() > maxChaines) {
                cache.clear();
            }
            lues.forEach((id, deps) -> {
                List<DependanceLegere> figees = List.copyOf(deps);
                cache.put(id, new Entree(versions.get(id), figees));
                resultat.addAll(figees);
            });
        }
        return resultat;
    }

    /** Nombre de lectures de {@code chain_dependency} faites (tests). */
    long lecturesEnBase() {
        return lectures.get();
    }

    /** Vide le cache (tests). */
    void vider() {
        cache.clear();
    }
}
