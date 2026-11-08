package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.VariableService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/variables", "/api/variables"})
public class VariableController {

    /** Valeur renvoyée à la place d'un secret. */
    public static final String MASQUE = "***";

    public record VariableRequest(@NotNull VariableScope scope, @NotNull Long scopeId,
                                  @NotNull String name, @NotNull String value, Boolean secret) {
    }

    public record VariableView(Long id, VariableScope scope, Long scopeId, String name,
                               String value, boolean secret) {
        static VariableView of(Variable v) {
            return new VariableView(v.getId(), v.getScope(), v.getScopeId(), v.getName(),
                    v.isSecret() ? MASQUE : v.getValue(), v.isSecret());
        }
    }

    private final VariableRepository repository;
    private final ApplicationRepository applicationRepository;
    private final ChainRepository chainRepository;
    private final AppAuth auth;

    public VariableController(VariableRepository repository, ApplicationRepository applicationRepository,
                              ChainRepository chainRepository, AppAuth auth) {
        this.repository = repository;
        this.applicationRepository = applicationRepository;
        this.chainRepository = chainRepository;
        this.auth = auth;
    }

    @GetMapping
    public List<VariableView> list(@RequestParam VariableScope scope, @RequestParam Long scopeId) {
        auth.assertRead(owner(scope, scopeId));
        return repository.findByScopeAndScopeIdOrderByName(scope, scopeId).stream().map(VariableView::of).toList();
    }

    @GetMapping("/{id}")
    public VariableView get(@PathVariable Long id) {
        Variable v = find(id);
        auth.assertRead(owner(v.getScope(), v.getScopeId()));
        return VariableView.of(v);
    }

    @PostMapping
    public VariableView create(@Valid @RequestBody VariableRequest req) {
        VariableService.validateName(req.name());
        auth.assertOperate(owner(req.scope(), req.scopeId()));
        if (repository.existsByScopeAndScopeIdAndName(req.scope(), req.scopeId(), req.name())) {
            throw new ConflictException("Variable déjà définie : " + req.name());
        }
        Variable v = new Variable();
        v.setScope(req.scope());
        v.setScopeId(req.scopeId());
        v.setName(req.name());
        v.setValue(req.value());
        v.setSecret(Boolean.TRUE.equals(req.secret()));
        return VariableView.of(enregistrer(v));
    }

    /**
     * La portée d'une variable existante est figée. Pour un secret déjà secret, la valeur « *** »
     * (celle que renvoie la lecture) signifie « inchangée » : la valeur stockée est conservée.
     */
    @PutMapping("/{id}")
    public VariableView update(@PathVariable Long id, @Valid @RequestBody VariableRequest req) {
        Variable v = find(id);
        auth.assertOperate(owner(v.getScope(), v.getScopeId()));
        if (v.getScope() != req.scope() || !v.getScopeId().equals(req.scopeId())) {
            throw new IllegalArgumentException("La portée d'une variable ne peut pas être modifiée");
        }
        VariableService.validateName(req.name());
        if (!v.getName().equals(req.name())
                && repository.existsByScopeAndScopeIdAndName(v.getScope(), v.getScopeId(), req.name())) {
            throw new ConflictException("Variable déjà définie : " + req.name());
        }
        boolean secret = Boolean.TRUE.equals(req.secret());
        if (v.isSecret() && !secret && MASQUE.equals(req.value())) {
            throw new IllegalArgumentException("Variable secrète : fournir la nouvelle valeur pour retirer le secret");
        }
        boolean inchangee = v.isSecret() && secret && MASQUE.equals(req.value());
        v.setName(req.name());
        v.setSecret(secret);
        if (!inchangee) {
            v.setValue(req.value());
        }
        return VariableView.of(enregistrer(v));
    }

    /** Course entre deux créations du même nom : la contrainte unique devient un 409. */
    private Variable enregistrer(Variable v) {
        try {
            return repository.saveAndFlush(v);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("Variable déjà définie : " + v.getName());
        }
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        Variable v = find(id);
        auth.assertOperate(owner(v.getScope(), v.getScopeId()));
        repository.deleteById(id);
    }

    /** Application propriétaire : l'application elle-même, ou celle de la chaîne. */
    private Application owner(VariableScope scope, Long scopeId) {
        if (scope == VariableScope.APPLICATION) {
            return applicationRepository.findById(scopeId)
                    .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + scopeId));
        }
        Chain chain = chainRepository.findById(scopeId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + scopeId));
        return chain.getApplication();
    }

    private Variable find(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Variable introuvable : " + id));
    }
}
