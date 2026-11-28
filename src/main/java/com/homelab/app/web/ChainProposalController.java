package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.scheduler.ChainProposalService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Propositions de mise en production : « prêt pour la production » (éditeur), liste « à publier » (titulaires du droit MEP),
 * retrait (auteur), refus avec motif (MEP). La publication se fait par {@code PUT /chains/{id}/design?proposalId=…}.
 */
@Tag(name = "Propositions (MEP)", description = "Propositions de mise en production et vérifications externes")
@RestController
@RequestMapping("/api/v1")
public class ChainProposalController {

    public record PropositionRequete(Long baseVersion, JsonNode state, String comment) {
    }

    public record RefusRequete(String comment) {
    }

    private final ChainProposalService service;
    private final AppAuth auth;

    public ChainProposalController(ChainProposalService service, AppAuth auth) {
        this.service = service;
        this.auth = auth;
    }

    /** Auteur : l'identité authentifiée ; sécurité coupée : {@code X-Operator} (« console » par défaut), comme l'audit. */
    private String qui(String header) {
        return auth.isEnabled() ? auth.operatorName() : OperatorIdentity.resolve(header);
    }

    @PostMapping("/chains/{id}/proposals")
    @ResponseStatus(HttpStatus.CREATED)
    public ChainProposalService.Vue proposer(@PathVariable Long id, @RequestBody PropositionRequete req,
                                             @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.proposer(id, req.baseVersion(), req.state(), req.comment(), qui(who));
    }

    @GetMapping("/chains/{id}/proposals")
    public List<ChainProposalService.Vue> deLaChaine(@PathVariable Long id,
                                                     @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.deLaChaine(id, qui(who));
    }

    /** « À publier » : propositions en attente des applications où la personne a le droit MEP. */
    @GetMapping("/proposals")
    public List<ChainProposalService.Vue> aPublier() {
        return service.aPublier();
    }

    @GetMapping("/proposals/{id}")
    public ChainProposalService.Vue lire(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.lire(id, qui(who));
    }

    /** Lance les vérifications externes de la proposition (titulaire de MEP) et renvoie la proposition avec leur résultat. */
    @PostMapping("/proposals/{id}/checks")
    public ChainProposalService.Vue verifier(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.verifier(id, qui(who));
    }

    @PostMapping("/proposals/{id}/withdraw")
    public ChainProposalService.Vue retirer(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.retirer(id, qui(who));
    }

    @PostMapping("/proposals/{id}/reject")
    public ChainProposalService.Vue refuser(@PathVariable Long id, @RequestBody RefusRequete req,
                                            @RequestHeader(value = "X-Operator", required = false) String who) {
        return service.refuser(id, req == null ? null : req.comment(), qui(who));
    }
}
