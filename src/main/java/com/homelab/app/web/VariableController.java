package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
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

@RestController
@RequestMapping({"/api/v1/variables", "/api/variables"})
public class VariableController {

    /** Valeur renvoyée à la place d'un secret. */
    public static final String MASQUE = VariableService.MASQUE;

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
    public Object list(@RequestParam VariableScope scope, @RequestParam Long scopeId,
                       @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        assertVariable(scope, scopeId, ActionDroit.READ);
        if (page == null && size == null) { // ancien format : tableau
            return repository.findByScopeAndScopeIdOrderByName(scope, scopeId).stream().map(VariableView::of).toList();
        }
        return PageResponse.of(repository.findByScopeAndScopeId(scope, scopeId, PageResponse.pageable(page, size,
                org.springframework.data.domain.Sort.by("name", "id"))).map(VariableView::of));
    }

    @GetMapping("/{id}")
    public VariableView get(@PathVariable Long id) {
        Variable v = find(id);
        assertVariable(v.getScope(), v.getScopeId(), ActionDroit.READ);
        return VariableView.of(v);
    }

    @PostMapping
    @Transactional
    public VariableView create(@Valid @RequestBody VariableRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        VariableService.validateName(req.name());
        verrouillerSiChaine(req.scope(), req.scopeId());
        assertVariable(req.scope(), req.scopeId(), ActionDroit.WRITE);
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
        if (deChaine(saved)) {
            chainRepository.bumpVersion(saved.getScopeId());
            audit.record("CREATE_VARIABLE", "chain " + saved.getScopeId(), OperatorIdentity.resolve(who),
                    objet(saved.getName()) + (saved.isSecret()
                            ? "secret créé (id " + saved.getId() + ")"
                            : "créée (id " + saved.getId() + ", valeur " + saved.getValue() + ")"));
        } else {
            audit.record("CREATE_VARIABLE", cible(saved.getId()), OperatorIdentity.resolve(who),
                    saved.isSecret()
                            ? "secret « " + saved.getName() + " » créé (id " + saved.getId() + ")"
                            : "variable « " + saved.getName() + " » créée (id " + saved.getId() + ", valeur " + saved.getValue() + ")");
        }
        return VariableView.of(saved);
    }

    /**
     * La portée d'une variable existante est figée. Pour un secret déjà secret, la valeur « *** »
     * (celle que renvoie la lecture) signifie « inchangée » : la valeur stockée est conservée.
     */
    @PutMapping("/{id}")
    @Transactional
    public VariableView update(@PathVariable Long id, @Valid @RequestBody VariableRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        verrouillerSiChaine(id);
        Variable v = find(id);
        assertVariable(v.getScope(), v.getScopeId(), ActionDroit.WRITE);
        if (v.getScope() != req.scope() || !v.getScopeId().equals(req.scopeId())) {
            throw new IllegalArgumentException("La portée d'une variable ne peut pas être modifiée");
        }
        VariableService.validateName(req.name());
        if (!v.getName().equals(req.name())
                && repository.existsByScopeAndScopeIdAndName(v.getScope(), v.getScopeId(), req.name())) {
            throw new ConflictException("Variable déjà définie : " + req.name());
        }
        boolean secret = Boolean.TRUE.equals(req.secret());
        String retrait = VariableService.problemeDeRetraitDuSecret(v.isSecret(), secret, req.value());
        if (retrait != null) {
            throw new IllegalArgumentException(retrait);
        }
        boolean inchangee = VariableService.valeurSecreteInchangee(v.isSecret(), secret, req.value());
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
        if (ancienSecret || saved.isSecret()) {
            // jamais de valeur en clair dès que la variable est ou était secrète
            diff.champMasque("valeur modifiée", ancienneValeur, saved.getValue());
        } else {
            diff.champ("value", ancienneValeur, saved.getValue());
        }
        if (deChaine(saved)) {
            chainRepository.bumpVersion(saved.getScopeId());
            audit.record("UPDATE_VARIABLE", "chain " + saved.getScopeId(), OperatorIdentity.resolve(who),
                    objet(ancienNom) + diff.resume());
        } else {
            audit.record("UPDATE_VARIABLE", cible(id), OperatorIdentity.resolve(who), diff.resume());
        }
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
        verrouillerSiChaine(id);
        Variable v = find(id);
        assertVariable(v.getScope(), v.getScopeId(), ActionDroit.WRITE);
        String nom = v.getName();
        boolean deChaine = deChaine(v);
        Long chaine = v.getScopeId();
        String codeApplication = owner(v.getScope(), v.getScopeId()).getCode();
        repository.deleteById(id);
        if (deChaine) {
            chainRepository.bumpVersion(chaine);
            audit.record("DELETE_VARIABLE", "chain " + chaine, OperatorIdentity.resolve(who),
                    objet(nom) + "supprimée (id " + id + ")");
        } else {
            audit.record("DELETE_VARIABLE", cible(id), OperatorIdentity.resolve(who),
                    "variable « " + nom + " » supprimée (id " + id + ")", codeApplication);
        }
    }

    /**
     * Une variable de portée {@code CHAIN} fait partie de la conception de la chaîne : chaque écriture verrouille
     * d'abord la chaîne (même ordre que la publication : chaîne puis variable), incrémente sa version (verrou de
     * l'éditeur, sinon sa prochaine publication supprimerait ou écraserait cette variable sans 409) et
     * s'inscrit dans l'audit sous la cible {@code chain <id>} (onglet Historique). Une variable d'application ne
     * touche aucune chaîne : comportement d'origine.
     */
    private void verrouillerSiChaine(VariableScope scope, Long scopeId) {
        if (scope == VariableScope.CHAIN) {
            chainRepository.lockById(scopeId)
                    .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + scopeId));
        }
    }

    /** Variable existante : sa portée est lue sans charger l'entité, puis sa chaîne verrouillée. */
    private void verrouillerSiChaine(Long id) {
        repository.porteeDe(id).ifPresent(p -> verrouillerSiChaine(p.getScope(), p.getScopeId()));
    }

    private static boolean deChaine(Variable v) {
        return v.getScope() == VariableScope.CHAIN;
    }

    /** Préfixe des détails d'audit sous la cible de la chaîne : la variable concernée. */
    private static String objet(String nom) {
        return "variable " + nom + " : ";
    }

    private static String cible(Long id) {
        return "variable " + id;
    }

    /** Application propriétaire : l'application elle-même, ou celle de la chaîne. */
    /**
     * Droit sur une variable : portée CHAINE = règle (environnement, application) de la chaîne ; portée
     * APPLICATION (ancien regroupement) = droit sur lui, inchangé.
     */
    private void assertVariable(VariableScope scope, Long scopeId, ActionDroit action) {
        if (scope == VariableScope.APPLICATION) {
            // portée héritée (ancien regroupement, supprimée par une tranche suivante) : plus de droit par regroupement,
            // seule l'administration peut encore y toucher
            auth.assertDroitGlobal(TypeDroit.ADMINISTRATION,
                    action == ActionDroit.READ ? ActionDroit.READ : ActionDroit.WRITE);
            return;
        }
        Chain chain = chainRepository.findById(scopeId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + scopeId));
        auth.assertDroit(chain, TypeDroit.VARIABLE, action);
    }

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
