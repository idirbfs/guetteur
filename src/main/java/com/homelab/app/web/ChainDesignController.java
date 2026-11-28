package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.scheduler.ChainDesignService;
import com.homelab.app.scheduler.ChainProposalService;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Publication atomique de la conception d'une chaîne (éditeur graphique). */
@Tag(name = "Conception et versions", description = "Publication d'une conception, versions, comparaison et restauration")
@RestController
@RequestMapping("/api/v1/chains")
public class ChainDesignController {

    private final ChainDesignService designService;
    private final ChainProposalService propositions;
    private final AppAuth auth;

    public ChainDesignController(ChainDesignService designService, ChainProposalService propositions, AppAuth auth) {
        this.designService = designService;
        this.propositions = propositions;
        this.auth = auth;
    }

    /**
     * Publie l'état voulu de la chaîne en une transaction : 409 si la version envoyée est périmée ou si
     * une production concernée est en cours, 400 (avec la liste des problèmes) si la conception est invalide.
     * Les droits ({@code AppAuth.assertDroit}) sont vérifiés par le service, sur l'application de la chaîne.
     */
    @PutMapping("/{id}/design")
    public DesignDto.DesignResult publish(@PathVariable Long id, @RequestBody DesignDto.DesignRequest req,
                                          @RequestHeader(value = "X-Operator", required = false) String who,
                                          @RequestParam(value = "proposalId", required = false) Long proposalId) {
        // avec proposalId : la proposition est marquée publiée dans la même transaction (droit MEP exigé dans les deux cas)
        if (proposalId != null) {
            String qui = auth.isEnabled() ? auth.operatorName() : OperatorIdentity.resolve(who);
            // vérifications externes refaites juste avant (aucun contrôle rouge ne passe), hors transaction
            propositions.verifierAvantPublication(id, proposalId, qui);
            return propositions.publierDepuis(id, proposalId, req, qui);
        }
        return designService.publish(id, req, OperatorIdentity.resolve(who));
    }
}
