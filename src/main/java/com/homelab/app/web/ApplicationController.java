package com.homelab.app.web;

import org.springframework.security.access.AccessDeniedException;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.securite.CatalogueDroits;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/applications", "/api/applications"})
public class ApplicationController {

    public record ApplicationRequest(@NotBlank String code, @NotBlank String name, String description) {
    }

    private final ApplicationRepository repository;
    private final ChainRepository chainRepository;
    private final VariableRepository variableRepository;
    private final AppAuth auth;
    private final CatalogueDroits catalogueDroits;

    public ApplicationController(ApplicationRepository repository, ChainRepository chainRepository,
                                 VariableRepository variableRepository, AppAuth auth,
                                 CatalogueDroits catalogueDroits) {
        this.repository = repository;
        this.chainRepository = chainRepository;
        this.variableRepository = variableRepository;
        this.auth = auth;
        this.catalogueDroits = catalogueDroits;
    }

    @GetMapping
    public List<Application> list() {
        var visibles = auth.applicationsVisibles();
        return repository.findAll().stream()
                .filter(a -> AppAuth.dans(visibles, a.getCode()))
                .toList();
    }

    @GetMapping("/{id}")
    public Application get(@PathVariable Long id) {
        Application app = trouver(id);
        if (!AppAuth.dans(auth.applicationsVisibles(), app.getCode())) {
            throw new AccessDeniedException("Droit manquant : GLOBAL:APPLICATION:READ");
        }
        return app;
    }

    private Application trouver(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + id));
    }

    @PostMapping
    @Transactional
    public Application create(@Valid @RequestBody ApplicationRequest req) {
        auth.assertDroitGlobal(TypeDroit.APPLICATION, ActionDroit.WRITE);
        Application app = new Application();
        app.setCode(req.code());
        app.setName(req.name());
        app.setDescription(req.description());
        Application creee = repository.save(app);
        catalogueDroits.applicationCreee(creee);
        return creee;
    }

    @PutMapping("/{id}")
    public Application update(@PathVariable Long id, @Valid @RequestBody ApplicationRequest req) {
        auth.assertDroitGlobal(TypeDroit.APPLICATION, ActionDroit.WRITE);
        Application app = trouver(id);
        app.setCode(req.code());
        app.setName(req.name());
        app.setDescription(req.description());
        return repository.save(app);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.APPLICATION, ActionDroit.WRITE);
        // verrou de la version de sécurité en premier (même ordre que la création et la réconciliation du catalogue)
        catalogueDroits.verrouillerAvantSuppression();
        // les variables n'ont pas de clé étrangère : elles ne doivent pas survivre à leur propriétaire
        chainRepository.findByApplicationIdOrderByName(id)
                .forEach(c -> variableRepository.deleteByScopeAndScopeId(VariableScope.CHAIN, c.getId()));
        variableRepository.deleteByScopeAndScopeId(VariableScope.APPLICATION, id);
        Application app = trouver(id);
        repository.deleteById(id);
        catalogueDroits.applicationSupprimee(app);
    }
}
