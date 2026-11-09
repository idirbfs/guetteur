package com.homelab.app.web;

import com.homelab.app.domain.*;
import com.homelab.app.repository.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping({"/api/v1/chains", "/api/chains"})
public class ChainController {

    public record ChainRequest(@NotNull Long applicationId, @NotBlank String name, String description) {
    }

    public record StepRequest(@NotNull Long jobId, @NotBlank String name, Integer orderHint) {
    }

    public record DependencyRequest(@NotNull Long stepId, @NotNull Long dependsOnStepId, DependencyCondition condition) {
    }

    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final JobRepository jobRepository;
    private final ApplicationRepository applicationRepository;
    private final JobTriggerRepository triggerRepository;
    private final VariableRepository variableRepository;
    private final AlertRuleRepository alertRuleRepository;
    private final ChainVersionRepository versionRepository;
    private final AppAuth auth;

    public ChainController(ChainRepository chainRepository, ChainStepRepository stepRepository,
                           ChainDependencyRepository dependencyRepository, JobRepository jobRepository,
                           ApplicationRepository applicationRepository, JobTriggerRepository triggerRepository,
                           VariableRepository variableRepository, AlertRuleRepository alertRuleRepository,
                           ChainVersionRepository versionRepository,
                           AppAuth auth) {
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
        this.jobRepository = jobRepository;
        this.applicationRepository = applicationRepository;
        this.triggerRepository = triggerRepository;
        this.variableRepository = variableRepository;
        this.alertRuleRepository = alertRuleRepository;
        this.versionRepository = versionRepository;
        this.auth = auth;
    }

    // ---- Chaînes ----

    @GetMapping
    public List<Chain> list(@RequestParam(required = false) Long applicationId) {
        if (applicationId != null) {
            Application app = applicationRepository.findById(applicationId)
                    .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + applicationId));
            auth.assertRead(app);
            return chainRepository.findByApplicationIdOrderByName(app.getId());
        }
        return chainRepository.findAll().stream()
                .filter(c -> auth.canAccessApplication(c.getApplication().getCode()))
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    public Chain get(@PathVariable Long id) {
        Chain chain = findChain(id);
        auth.assertRead(chain.getApplication());
        return chain;
    }

    @PostMapping
    public Chain create(@Valid @RequestBody ChainRequest req) {
        Application app = applicationRepository.findById(req.applicationId())
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + req.applicationId()));
        auth.assertOperate(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName(req.name());
        chain.setDescription(req.description());
        return chainRepository.save(chain);
    }

    @PutMapping("/{id}")
    public Chain update(@PathVariable Long id, @Valid @RequestBody ChainRequest req) {
        Chain chain = findChain(id);
        auth.assertOperate(chain.getApplication());
        if (!chain.getApplication().getId().equals(req.applicationId())) {
            chain.setApplication(applicationRepository.findById(req.applicationId())
                    .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + req.applicationId())));
        }
        chain.setName(req.name());
        chain.setDescription(req.description());
        return chainRepository.save(chain);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id) {
        auth.assertOperate(findChain(id).getApplication());
        // les déclencheurs de la chaîne ne survivent pas (pas de clé étrangère : ils deviendraient orphelins)
        triggerRepository.deleteAll(triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, id));
        dependencyRepository.deleteAll(dependencyRepository.findByStepChainId(id));
        stepRepository.deleteAll(stepRepository.findByChainIdOrderByOrderHintAscNameAsc(id));
        variableRepository.deleteByScopeAndScopeId(VariableScope.CHAIN, id);
        // clé étrangère sans cascade : la règle d'alerte bloquerait sinon la suppression
        alertRuleRepository.deleteById(id);
        // clé étrangère sans cascade : les instantanés de versions sont supprimés avant la chaîne
        versionRepository.deleteByChainId(id);
        chainRepository.deleteById(id);
    }

    // ---- Étapes ----

    @GetMapping("/{id}/steps")
    public List<ChainStep> steps(@PathVariable Long id, @RequestParam(defaultValue = "false") boolean includeRetired) {
        findChain(id);
        return includeRetired
                ? stepRepository.findByChainIdOrderByOrderHintAscNameAsc(id)
                : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(id);
    }

    @PostMapping("/{id}/steps")
    public ChainStep addStep(@PathVariable Long id, @Valid @RequestBody StepRequest req) {
        Chain chain = findChain(id);
        Job job = jobRepository.findById(req.jobId())
                .orElseThrow(() -> new ResourceNotFoundException("Job introuvable : " + req.jobId()));
        ChainStep step = new ChainStep();
        step.setChain(chain);
        step.setJob(job);
        step.setName(req.name());
        step.setOrderHint(req.orderHint() != null ? req.orderHint() : 0);
        return stepRepository.save(step);
    }

    @PutMapping("/{id}/steps/{stepId}")
    public ChainStep updateStep(@PathVariable Long id, @PathVariable Long stepId, @Valid @RequestBody StepRequest req) {
        ChainStep step = findStep(id, stepId);
        if (!step.getJob().getId().equals(req.jobId())) {
            Job job = jobRepository.findById(req.jobId())
                    .orElseThrow(() -> new ResourceNotFoundException("Job introuvable : " + req.jobId()));
            step.setJob(job);
        }
        step.setName(req.name());
        if (req.orderHint() != null) {
            step.setOrderHint(req.orderHint());
        }
        return stepRepository.save(step);
    }

    @DeleteMapping("/{id}/steps/{stepId}")
    @Transactional
    public void deleteStep(@PathVariable Long id, @PathVariable Long stepId) {
        ChainStep step = findStep(id, stepId);
        dependencyRepository.deleteAll(dependencyRepository.findByStepChainId(id).stream()
                .filter(dep -> dep.getStep().getId().equals(stepId) || dep.getDependsOnStep().getId().equals(stepId))
                .toList());
        stepRepository.delete(step);
    }

    // ---- Dépendances ----

    @GetMapping("/{id}/dependencies")
    public List<ChainDependency> dependencies(@PathVariable Long id,
                                              @RequestParam(defaultValue = "false") boolean includeRetired) {
        findChain(id);
        return includeRetired
                ? dependencyRepository.findByStepChainId(id)
                : dependencyRepository.findActiveByChainId(id);
    }

    @PostMapping("/{id}/dependencies")
    public ChainDependency addDependency(@PathVariable Long id, @Valid @RequestBody DependencyRequest req) {
        findChain(id);
        ChainStep step = findStep(id, req.stepId());
        ChainStep dependsOn = findStep(id, req.dependsOnStepId());
        if (step.isRetired() || dependsOn.isRetired()) {
            throw new IllegalArgumentException("Une étape retirée ne peut pas porter ni recevoir de dépendance");
        }
        if (step.getId().equals(dependsOn.getId())) {
            throw new IllegalArgumentException("Une étape ne peut pas dépendre d'elle-même");
        }
        if (createsCycle(id, step.getId(), dependsOn.getId())) {
            throw new IllegalArgumentException("Cette dépendance créerait un cycle dans la chaîne");
        }
        ChainDependency dep = new ChainDependency();
        dep.setStep(step);
        dep.setDependsOnStep(dependsOn);
        dep.setCondition(req.condition() != null ? req.condition() : DependencyCondition.ON_SUCCESS);
        return dependencyRepository.save(dep);
    }

    @DeleteMapping("/{id}/dependencies/{depId}")
    @Transactional
    public void deleteDependency(@PathVariable Long id, @PathVariable Long depId) {
        findChain(id);
        ChainDependency dep = dependencyRepository.findById(depId)
                .orElseThrow(() -> new ResourceNotFoundException("Dépendance introuvable : " + depId));
        dependencyRepository.delete(dep);
    }

    /**
     * Vrai si ajouter « stepId dépend de dependsOnStepId » ferme un cycle, c'est-à-dire si
     * dependsOnStepId dépend déjà (directement ou non) de stepId. Parcours en profondeur.
     */
    private boolean createsCycle(Long chainId, Long stepId, Long dependsOnStepId) {
        Map<Long, List<Long>> prerequis = new HashMap<>();
        for (ChainDependency d : dependencyRepository.findActiveByChainId(chainId)) {
            prerequis.computeIfAbsent(d.getStep().getId(), k -> new ArrayList<>())
                    .add(d.getDependsOnStep().getId());
        }
        Set<Long> visites = new HashSet<>();
        Deque<Long> pile = new ArrayDeque<>();
        pile.push(dependsOnStepId);
        while (!pile.isEmpty()) {
            Long courant = pile.pop();
            if (courant.equals(stepId)) {
                return true;
            }
            if (visites.add(courant)) {
                prerequis.getOrDefault(courant, List.of()).forEach(pile::push);
            }
        }
        return false;
    }

    private Chain findChain(Long id) {
        return chainRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }

    private ChainStep findStep(Long chainId, Long stepId) {
        ChainStep step = stepRepository.findById(stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Étape introuvable : " + stepId));
        if (!step.getChain().getId().equals(chainId)) {
            throw new ResourceNotFoundException("Étape " + stepId + " n'appartient pas à la chaîne " + chainId);
        }
        return step;
    }
}
