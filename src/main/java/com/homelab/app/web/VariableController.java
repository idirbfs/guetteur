package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.VariableService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Objects;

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
    private final AuditService audit;

    public VariableController(VariableRepository repository, ApplicationRepository applicationRepository,
                              ChainRepository chainRepository, AppAuth auth, AuditService audit) {
        this.audit = audit;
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
    @Transactional
    public VariableView create(@Valid @RequestBody VariableRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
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
        Variable saved = enregistrer(v);
        // jamais la valeur d'un secret dans l'audit
        audit.record("CREATE_VARIABLE", cible(saved.getId()), OperatorIdentity.resolve(who),
                saved.isSecret()
                        ? "secret « " + saved.getName() + " » créé (id " + saved.getId() + ")"
                        : "variable « " + saved.getName() + " » créée (id " + saved.getId() + ", valeur " + saved.getValue() + ")");
        return VariableView.of(saved);
    }

    /**
     * La portée d'une variable existante est figée. Pour un secret déjà secret, la valeur « *** »
     * (celle que renvoie la lecture) signifie « inchangée » : la valeur stockée est conservée.
     */
    @PutMapping("/{id}")
    @Transactional
    public VariableView update(@PathVariable Long id, @Valid @RequestBody VariableRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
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
        String ancienNom = v.getName();
        boolean ancienSecret = v.isSecret();
        String ancienneValeur = v.getValue();
        v.setName(req.name());
        v.setSecret(secret);
        if (!inchangee) {
            v.setValue(req.value());
        }
        Variable saved = enregistrer(v);
        AuditDiff diff = new AuditDiff()
                .champ("name", ancienNom, saved.getName())
                .champ("secret", ancienSecret, saved.isSecret());
        boolean valeurChangee = !Objects.equals(ancienneValeur, saved.getValue());
        if (ancienSecret || saved.isSecret()) {
            // jamais de valeur en clair dès que la variable est ou était secrète
            diff.champMasque(valeurChangee);
        } else {
            diff.champ("value", ancienneValeur, saved.getValue());
        }
        audit.record("UPDATE_VARIABLE", cible(id), OperatorIdentity.resolve(who), diff.resume());
        return VariableView.of(saved);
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
    @Transactional
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        Variable v = find(id);
        auth.assertOperate(owner(v.getScope(), v.getScopeId()));
        String nom = v.getName();
        repository.deleteById(id);
        audit.record("DELETE_VARIABLE", cible(id), OperatorIdentity.resolve(who),
                "variable « " + nom + " » supprimée (id " + id + ")");
    }

    private static String cible(Long id) {
        return "variable " + id;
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
