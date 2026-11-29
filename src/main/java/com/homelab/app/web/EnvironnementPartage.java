package com.homelab.app.web;

import com.homelab.app.domain.Environment;
import com.homelab.app.repository.EnvironmentRepository;

import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Environnement avec lequel une connexion, un calendrier ou une ressource est partagé (#281) : identifiant et code,
 * rien d'autre.
 */
public record EnvironnementPartage(Long id, String code) {

    static List<EnvironnementPartage> de(Collection<Environment> environnements) {
        return environnements.stream().map(e -> new EnvironnementPartage(e.getId(), e.getCode()))
                .sorted(Comparator.comparing(EnvironnementPartage::code)).toList();
    }

    /** Environnements désignés par leurs identifiants (404 si l'un est inconnu) ; doublons ignorés. */
    static Set<Environment> resoudre(EnvironmentRepository repository, List<Long> ids) {
        Set<Environment> resultat = new LinkedHashSet<>();
        for (Long id : new LinkedHashSet<>(ids)) {
            resultat.add(repository.findById(id)
                    .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id)));
        }
        return resultat;
    }
}
