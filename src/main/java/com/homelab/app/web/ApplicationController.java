package com.homelab.app.web;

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
        var allowed = auth.allowedAppsCodes();
        return repository.findAll().stream()
                .filter(a -> allowed.contains("*") || allowed.contains(a.getCode()))
                .toList();
    }

    @GetMapping("/{id}")
    public Application get(@PathVariable Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + id));
    }

    @PostMapping
    public Application create(@Valid @RequestBody ApplicationRequest req) {
        auth.assertAdmin();
        Application app = new Application();
        app.setCode(req.code());
        app.setName(req.name());
        app.setDescription(req.description());
        return repository.save(app);
    }

    @PutMapping("/{id}")
    public Application update(@PathVariable Long id, @Valid @RequestBody ApplicationRequest req) {
        auth.assertAdmin();
        Application app = get(id);
        app.setCode(req.code());
        app.setName(req.name());
        app.setDescription(req.description());
        return repository.save(app);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id) {
        auth.assertAdmin();
        // les variables n'ont pas de clé étrangère : elles ne doivent pas survivre à leur propriétaire
        chainRepository.findByApplicationIdOrderByName(id)
                .forEach(c -> variableRepository.deleteByScopeAndScopeId(VariableScope.CHAIN, c.getId()));
        variableRepository.deleteByScopeAndScopeId(VariableScope.APPLICATION, id);
        repository.deleteById(id);
    }
}
