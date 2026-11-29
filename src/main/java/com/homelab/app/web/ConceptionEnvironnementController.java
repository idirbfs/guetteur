package com.homelab.app.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.scheduler.ConceptionEnvironnementService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Brouillon et proposition de conception d'un environnement (#276). */
@Tag(name = "Conception d'environnement", description = "Brouillon par auteur et proposition groupée d'un environnement et de ses applications")
@RestController
@RequestMapping("/api/v1/environments")
public class ConceptionEnvironnementController {

    public record BrouillonRequete(Long baseVersion, JsonNode state) {
    }

    public record PropositionRequete(Long baseVersion, String comment) {
    }

    private final ConceptionEnvironnementService service;
    private final AppAuth auth;

    public ConceptionEnvironnementController(ConceptionEnvironnementService service, AppAuth auth) {
        this.service = service;
        this.auth = auth;
    }

    /** Brouillon de la personne ; 204 s'il n'y en a pas. Droit CHAINE:WRITE sur l'environnement. */
    @GetMapping("/{id}/draft")
    public ResponseEntity<ConceptionEnvironnementService.Brouillon> lire(@PathVariable long id,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.brouillon(id, auth.identite(who)).map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PutMapping("/{id}/draft")
    public ConceptionEnvironnementService.Brouillon enregistrer(@PathVariable long id, @RequestBody BrouillonRequete req,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        if (req == null) {
            throw new RequeteInvalide("Corps obligatoire : {baseVersion, state}");
        }
        return service.enregistrer(id, req.baseVersion(), req.state(), auth.identite(who));
    }

    @DeleteMapping("/{id}/draft")
    public ResponseEntity<Void> supprimer(@PathVariable long id,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        service.supprimer(id, auth.identite(who));
        return ResponseEntity.noContent().build();
    }

    /** Fige le brouillon d'environnement et propose les applications dont la personne a un brouillon ; 409 sans brouillon. */
    @PostMapping("/{id}/proposals")
    public ConceptionEnvironnementService.Proposition proposer(@PathVariable long id,
            @RequestBody(required = false) PropositionRequete req,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.proposer(id, req == null ? null : req.baseVersion(), req == null ? null : req.comment(),
                auth.identite(who));
    }

    /** Relecture, application par application (auteur ou titulaire de MEP sur l'environnement, 404 sinon). */
    @GetMapping("/{id}/proposals/{pid}")
    public ConceptionEnvironnementService.Proposition proposition(@PathVariable long id, @PathVariable long pid,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.lire(id, pid, auth.identite(who));
    }
}
