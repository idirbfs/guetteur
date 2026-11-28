package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.scheduler.PortabiliteService;
import com.homelab.app.web.PortabiliteDto.PromotionRequest;
import com.homelab.app.web.PortabiliteDto.Rapport;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Export/import YAML de la conception et promotion d'un environnement à l'autre (CLI {@code schedctl}).
 * Les droits sont vérifiés par {@link PortabiliteService} et les services de conception qu'il réutilise.
 */
@Tag(name = "Portabilité", description = "Export, import et promotion")
@RestController
@RequestMapping("/api/v1")
public class PortabiliteController {

    private static final MediaType YAML = MediaType.parseMediaType("application/yaml;charset=UTF-8");

    private final PortabiliteService service;
    private final AppAuth auth;

    public PortabiliteController(PortabiliteService service, AppAuth auth) {
        this.service = service;
        this.auth = auth;
    }

    @GetMapping("/chains/{id}/export")
    public ResponseEntity<String> exporterChaine(@PathVariable Long id) {
        return ResponseEntity.ok().contentType(YAML).body(service.versYaml(service.exporterChaine(id)));
    }

    @GetMapping("/environments/{code}/export")
    public ResponseEntity<String> exporterEnvironnement(@PathVariable String code) {
        return ResponseEntity.ok().contentType(YAML).body(service.versYaml(service.exporterEnvironnement(code, null)));
    }

    /** Corps : le document YAML. 400 (liste {@code problems}) si invalide, 409 si une production est en cours. */
    @PostMapping(value = "/environments/{code}/import",
            consumes = {"application/yaml", "application/x-yaml", "text/yaml", "text/plain", "application/octet-stream"})
    public Rapport importer(@PathVariable String code, @RequestBody String corps,
                            @RequestParam(defaultValue = "false") boolean dryRun,
                            @RequestParam(required = false) String comment,
                            @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.importer(code, service.lireYaml(corps), dryRun, comment, null, qui(who), "IMPORT_CHAIN");
    }

    @PostMapping("/chains/{id}/promote")
    public Rapport promouvoirChaine(@PathVariable Long id, @RequestBody PromotionRequest req,
                                    @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.promouvoirChaine(id, req.to(), Boolean.TRUE.equals(req.dryRun()), req.comment(),
                req.secretValues(), qui(who));
    }

    @PostMapping("/environments/{code}/promote")
    public Rapport promouvoirEnvironnement(@PathVariable String code, @RequestBody PromotionRequest req,
                                           @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.promouvoirEnvironnement(code, req.to(), req.chains(), Boolean.TRUE.equals(req.dryRun()),
                req.comment(), req.secretValues(), qui(who));
    }

    private String qui(String who) {
        return auth.isEnabled() ? auth.operatorName() : OperatorIdentity.resolve(who);
    }
}
