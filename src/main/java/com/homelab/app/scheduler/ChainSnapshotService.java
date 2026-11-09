package com.homelab.app.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Instantané JSON complet de la conception courante d'une chaîne, tel qu'enregistré dans
 * {@code chain_version} à chaque publication : la chaîne, ses étapes non retirées, les jobs qu'elles
 * utilisent et les liens entre elles. Ordre déterministe (étapes par ordre puis id, jobs par id, liens par
 * étape puis prérequis) : deux instantanés d'un même état sont identiques octet pour octet.
 * Aucune valeur de variable n'y figure (les secrets n'entrent jamais dans un instantané).
 */
@Service
public class ChainSnapshotService {

    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final ObjectMapper json;

    public ChainSnapshotService(ChainRepository chainRepository, ChainStepRepository stepRepository,
                                ChainDependencyRepository dependencyRepository, ObjectMapper json) {
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
        this.json = json;
    }

    @Transactional
    public String snapshot(Long chainId) {
        Chain chain = chainRepository.findById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
        List<ChainStep> etapes = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chainId)
                .stream()
                .sorted(Comparator.comparing(ChainStep::getOrderHint).thenComparing(ChainStep::getId))
                .toList();
        Map<Long, Job> jobs = new TreeMap<>();
        etapes.forEach(s -> jobs.putIfAbsent(s.getJob().getId(), s.getJob()));
        // liens actifs = entre deux étapes non retirées
        List<ChainDependency> liens = dependencyRepository.findActiveByChainId(chainId).stream()
                .sorted(Comparator.comparing((ChainDependency d) -> d.getStep().getId())
                        .thenComparing(d -> d.getDependsOnStep().getId()))
                .toList();

        Map<String, Object> racine = new LinkedHashMap<>();
        racine.put("chain", objet("id", chain.getId(), "name", chain.getName()));
        racine.put("steps", etapes.stream()
                .map(s -> objet("id", s.getId(), "name", s.getName(), "jobId", s.getJob().getId()))
                .toList());
        racine.put("jobs", jobs.values().stream().map(ChainSnapshotService::job).toList());
        racine.put("dependencies", liens.stream()
                .map(d -> objet("stepId", d.getStep().getId(), "dependsOnStepId", d.getDependsOnStep().getId(),
                        "condition", d.getCondition().name()))
                .toList());
        try {
            return json.writeValueAsString(racine);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Instantané de la chaîne " + chainId + " impossible à sérialiser", e);
        }
    }

    private static Map<String, Object> job(Job j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.getId());
        m.put("name", j.getName());
        m.put("type", j.getType() == null ? null : j.getType().name());
        m.put("taskPayload", j.getTaskPayload());
        m.put("timeoutSeconds", j.getTimeoutSeconds());
        m.put("retryCount", j.getRetryCount());
        m.put("retryDelaySeconds", j.getRetryDelaySeconds());
        return m;
    }

    /** Objet JSON aux clés ordonnées : paires clé, valeur. */
    private static Map<String, Object> objet(Object... clesValeurs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < clesValeurs.length; i += 2) {
            m.put((String) clesValeurs[i], clesValeurs[i + 1]);
        }
        return m;
    }
}
