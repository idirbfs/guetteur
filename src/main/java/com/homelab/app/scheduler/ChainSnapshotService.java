package com.homelab.app.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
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
 * utilisent, les liens entre elles, ses déclencheurs, ses variables (portée {@code CHAIN}) et sa règle
 * d'alerte ({@code null} sans règle). Ordre déterministe (étapes par ordre puis id, jobs par id, liens par
 * étape puis prérequis, déclencheurs par id, variables par nom) : deux instantanés d'un même état sont
 * identiques octet pour octet. Chaque étape porte sa position {@code x}/{@code y} ({@code null} sans
 * position) : un futur retour arrière restaure aussi la disposition. La valeur d'une variable secrète n'y figure jamais (nom et indicateur
 * seulement : un retour arrière devra la redemander), ni l'URL du webhook (seulement {@code webhookConfigured}).
 */
@Service
public class ChainSnapshotService {

    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final JobTriggerRepository triggerRepository;
    private final VariableRepository variableRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final ObjectMapper json;
    private final LiensRessourcesJob liensRessources;

    public ChainSnapshotService(ChainRepository chainRepository, ChainStepRepository stepRepository,
                                ChainDependencyRepository dependencyRepository, JobTriggerRepository triggerRepository,
                                VariableRepository variableRepository, AlertRuleRepository alertRuleRepository,
                                ObjectMapper json, LiensRessourcesJob liensRessources) {
        this.liensRessources = liensRessources;
        this.triggerRepository = triggerRepository;
        this.variableRepository = variableRepository;
        this.alertRuleRepository = alertRuleRepository;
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
                .map(s -> objet("id", s.getId(), "name", s.getName(), "jobId", s.getJob().getId(),
                        "x", s.getPosX(), "y", s.getPosY(), "consigne", s.getConsigne(),
                        "actionConseillee", s.getActionConseillee()))
                .toList());
        racine.put("jobs", jobs.values().stream().map(this::job).toList());
        racine.put("dependencies", liens.stream()
                .map(d -> objet("stepId", d.getStep().getId(), "dependsOnStepId", d.getDependsOnStep().getId(),
                        "condition", d.getCondition().name()))
                .toList());
        racine.put("triggers", triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chainId).stream()
                .sorted(Comparator.comparing(JobTrigger::getId))
                .map(ChainSnapshotService::declencheur)
                .toList());
        racine.put("variables", variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chainId)
                .stream()
                .sorted(Comparator.comparing(Variable::getName))
                .map(ChainSnapshotService::variable)
                .toList());
        racine.put("alertRule", alertRuleRepository.findById(chainId)
                .map(r -> objet("onFailure", r.isOnFailure(), "onOverrun", r.isOnOverrun(),
                        "overrunFactor", r.getOverrunFactor(), "webhookConfigured", r.getWebhookUrl() != null))
                .orElse(null));
        try {
            return json.writeValueAsString(racine);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Instantané de la chaîne " + chainId + " impossible à sérialiser", e);
        }
    }

    private Map<String, Object> job(Job j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.getId());
        m.put("name", j.getName());
        m.put("type", j.getType() == null ? null : j.getType().name());
        m.put("taskPayload", j.getTaskPayload());
        m.put("timeoutSeconds", j.getTimeoutSeconds());
        m.put("retryCount", j.getRetryCount());
        m.put("retryDelaySeconds", j.getRetryDelaySeconds());
        m.put("propagerErreur", j.getPropagerErreur());
        m.put("priorite", j.getPriorite());
        // ressources par NOM (un retour arrière les retrouve par nom dans l'environnement de la chaîne)
        m.put("ressources", liensRessources.pourInstantane(j.getId()));
        m.put("sorties", j.getSorties());
        // le NOM de l'agent (ni son id, ni son jeton, ni son empreinte) : un retour arrière le retrouve par son nom
        m.put("agent", j.getAgent() == null ? null : j.getAgent().getNom());
        return m;
    }

    private static Map<String, Object> declencheur(JobTrigger t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("scheduleType", t.getScheduleType() == null ? null : t.getScheduleType().name());
        m.put("cronExpression", t.getCronExpression());
        m.put("cycleSeconds", t.getCycleSeconds());
        m.put("windowStartTime", t.getWindowStartTime() == null ? null : t.getWindowStartTime().toString());
        m.put("windowEndTime", t.getWindowEndTime() == null ? null : t.getWindowEndTime().toString());
        m.put("calendarId", t.getCalendar() == null ? null : t.getCalendar().getId());
        m.put("catchUpPolicy", t.getCatchUpPolicy() == null ? null : t.getCatchUpPolicy().name());
        m.put("productionDateOffset", t.getProductionDateOffset());
        m.put("enabled", t.getEnabled());
        m.put("webhookMapping", t.getWebhookMapping()); // ni jeton ni son hachage
        return m;
    }

    /** Valeur seulement pour une variable non secrète : la clé {@code value} est absente pour un secret. */
    private static Map<String, Object> variable(Variable v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", v.getId());
        m.put("name", v.getName());
        m.put("secret", v.isSecret());
        if (!v.isSecret()) {
            m.put("value", v.getValue());
        }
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
