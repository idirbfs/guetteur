package com.homelab.app.web;

import com.homelab.app.scheduler.ChainDesignService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Publication atomique de la conception d'une chaîne (éditeur graphique). */
@RestController
@RequestMapping({"/api/v1/chains", "/api/chains"})
public class ChainDesignController {

    private final ChainDesignService designService;

    public ChainDesignController(ChainDesignService designService) {
        this.designService = designService;
    }

    /**
     * Publie l'état voulu de la chaîne en une transaction : 409 si la version envoyée est périmée ou si
     * une production concernée est en cours, 400 (avec la liste des problèmes) si la conception est invalide.
     * Les droits ({@code AppAuth.assertOperate}) sont vérifiés par le service, sur l'application de la chaîne.
     */
    @PutMapping("/{id}/design")
    public DesignDto.DesignResult publish(@PathVariable Long id, @RequestBody DesignDto.DesignRequest req,
                                          @RequestHeader(value = "X-Operator", required = false) String who) {
        return designService.publish(id, req, OperatorIdentity.resolve(who));
    }
}
