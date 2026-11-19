package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.VariableRepository;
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

    public ApplicationController(ApplicationRepository repository, ChainRepository chainRepository,
                                 VariableRepository variableRepository, AppAuth auth) {
        this.repository = repository;
        this.chainRepository = chainRepository;
        this.variableRepository = variableRepository;
        this.auth = auth;
    }

    @GetMapping
    public List<Application> list() {
        if (!auth.possedeGlobal(TypeDroit.APPLICATION, ActionDroit.READ)) {
            return List.of(); // plus de droit par ancien regroupement : seul le droit global les rend visibles
        }
        return repository.findAll();
    }

    @GetMapping("/{id}")
    public Application get(@PathVariable Long id) {
        Application app = trouver(id);
        auth.assertDroitGlobal(TypeDroit.APPLICATION, ActionDroit.READ);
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
        // les variables n'ont pas de clé étrangère : elles ne doivent pas survivre à leur propriétaire
        chainRepository.findByApplicationIdOrderByName(id)
                .forEach(c -> variableRepository.deleteByScopeAndScopeId(VariableScope.CHAIN, c.getId()));
        variableRepository.deleteByScopeAndScopeId(VariableScope.APPLICATION, id);
        trouver(id);
        repository.deleteById(id);
    }
}
