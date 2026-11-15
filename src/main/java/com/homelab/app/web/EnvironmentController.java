package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.EnvironmentRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/environments", "/api/environments"})
public class EnvironmentController {

    public record EnvironmentRequest(@NotBlank String code, String description) {
    }

    private final EnvironmentRepository repository;
    private final AppAuth auth;

    public EnvironmentController(EnvironmentRepository repository, AppAuth auth) {
        this.repository = repository;
        this.auth = auth;
    }

    @GetMapping
    public List<Environment> list() {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);
        return repository.findAll();
    }

    @GetMapping("/{id}")
    public Environment get(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
    }

    @PostMapping
    public Environment create(@Valid @RequestBody EnvironmentRequest req) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        Environment env = new Environment();
        env.setCode(req.code());
        env.setDescription(req.description());
        return repository.save(env);
    }

    @PutMapping("/{id}")
    public Environment update(@PathVariable Long id, @Valid @RequestBody EnvironmentRequest req) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        Environment env = repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
        env.setCode(req.code());
        env.setDescription(req.description());
        return repository.save(env);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        repository.deleteById(id);
    }
}
