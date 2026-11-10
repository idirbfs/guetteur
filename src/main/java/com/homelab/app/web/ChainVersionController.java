package com.homelab.app.web;

import com.homelab.app.scheduler.ChainDesignService;
import com.homelab.app.scheduler.ChainVersionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Versions de conception d'une chaîne : lecture, comparaison et retour arrière. */
@RestController
@RequestMapping({"/api/v1/chains", "/api/chains"})
public class ChainVersionController {

    private final ChainVersionService versionService;
    private final ChainDesignService designService;

    public ChainVersionController(ChainVersionService versionService, ChainDesignService designService) {
        this.versionService = versionService;
        this.designService = designService;
    }

    /** Liste paginée (page, size ; plus récente d'abord), sans contenu. Droit de lecture sur l'application. */
    @GetMapping("/{id}/versions")
    public VersionDto.PageDeVersions list(@PathVariable Long id, @RequestParam(required = false) Integer page,
                                          @RequestParam(required = false) Integer size) {
        return versionService.lister(id, page, size);
    }

    /** Différences structurées entre deux versions (à déclarer avant {@code /{numero}} : chemin littéral). */
    @GetMapping("/{id}/versions/compare")
    public VersionDto.Comparaison compare(@PathVariable Long id, @RequestParam(required = false) Long from,
                                          @RequestParam(required = false) Long to) {
        if (from == null || to == null) {
            throw new IllegalArgumentException("Les paramètres from et to (numéros de version) sont obligatoires");
        }
        return versionService.comparer(id, from, to);
    }

    /** Une version avec son instantané ({@code taskPayload} masqué sans droit d'écriture). */
    @GetMapping("/{id}/versions/{numero}")
    public VersionDto.Detail get(@PathVariable Long id, @PathVariable Long numero) {
        return versionService.lire(id, numero);
    }
}
