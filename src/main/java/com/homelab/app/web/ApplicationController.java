package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/applications", "/api/applications"})
public class ApplicationController {

    public record ApplicationRequest(@NotBlank String code, @NotBlank String name, String description) {
    }

    private final ApplicationRepository repository;
    private final AppAuth auth;

    public ApplicationController(ApplicationRepository repository, AppAuth auth) {
        this.repository = repository;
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
    public void delete(@PathVariable Long id) {
        auth.assertAdmin();
        repository.deleteById(id);
    }
}
