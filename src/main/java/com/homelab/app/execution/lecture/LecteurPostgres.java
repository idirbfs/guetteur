package com.homelab.app.execution.lecture;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Mode {@code postgres} : l'état vit dans postgres, les écrans le lisent par leurs requêtes ; la façade n'ajoute rien. */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "postgres", matchIfMissing = true)
public class LecteurPostgres implements LecteurExecutions {

    @Override
    public boolean actif() {
        return false;
    }

    @Override
    public List<ProductionVue> productions(Set<Long> chaines) {
        return List.of();
    }

    @Override
    public Optional<ProductionVue> production(long productionId) {
        return Optional.empty();
    }

    @Override
    public Production entite(ProductionVue production) {
        throw new UnsupportedOperationException("Aucune production du magasin en mode postgres");
    }

    @Override
    public List<Run> entitesDesRuns(ProductionVue production) {
        throw new UnsupportedOperationException("Aucun run du magasin en mode postgres");
    }

    @Override
    public List<EchantillonDuree> echantillonsDuree(long jobId) {
        return List.of();
    }

    @Override
    public Set<Long> idsDesProductions() {
        return Set.of();
    }

    @Override
    public Map<Long, String> nomsDesJobs(java.util.Collection<Long> ids) {
        return Map.of();
    }

    @Override
    public Map<Long, String> nomsDesAgents(java.util.Collection<Long> ids) {
        return Map.of();
    }
}
