package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Recherche globale du menu latéral : voir {@link RechercheService}. */
@Tag(name = "Recherche", description = "Recherche globale")
@RestController
@RequestMapping("/api/v1/search")
public class RechercheController {

    private final RechercheService service;

    public RechercheController(RechercheService service) {
        this.service = service;
    }

    @GetMapping
    public RechercheService.Resultat rechercher(@RequestParam(required = false) String q,
                                                @RequestParam(required = false) Integer limit) {
        return service.rechercher(q, limit == null ? RechercheService.LIMITE_PAR_DEFAUT : limit);
    }
}
