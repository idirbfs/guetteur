package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Chain;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.scheduler.AuditService;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;

/**
 * Règle d'alerte d'une chaîne. GET renvoie la règle ({@code configured = true}), ou, s'il n'y en a pas
 * et sans la créer, le comportement effectif d'une chaîne sans règle ({@code configured = false}) :
 * échecs notifiés au webhook global ({@code onFailure = true}), pas d'alerte de dépassement.
 * PUT crée ou remplace la règle.
 */
@Tag(name = "Alertes", description = "Règles d'alerte d'une application")
@RestController
@RequestMapping("/api/v1/chains")
public class AlertRuleController {

    /** Champs absents : {@code false}, facteur 2.0, webhook global. */
    public record AlertRuleRequest(Boolean onFailure, Boolean onOverrun, BigDecimal overrunFactor, String webhookUrl) {
    }

    /** {@code configured} : une règle est enregistrée pour la chaîne. */
    public record AlertRuleView(Long chainId, boolean onFailure, boolean onOverrun, BigDecimal overrunFactor,
                                String webhookUrl, boolean configured) {
        static AlertRuleView of(AlertRule r) {
            return new AlertRuleView(r.getChainId(), r.isOnFailure(), r.isOnOverrun(), r.getOverrunFactor(),
                    r.getWebhookUrl(), true);
        }

        /** Sans règle : échecs vers le webhook global (comportement historique), pas de dépassement. */
        static AlertRuleView sansRegle(Long chainId) {
            return new AlertRuleView(chainId, true, false, AlertRule.FACTEUR_PAR_DEFAUT, null, false);
        }
    }

    private final AlertRuleRepository repository;
    private final ChainRepository chainRepository;
    private final AppAuth auth;
    private final AuditService audit;

    public AlertRuleController(AlertRuleRepository repository, ChainRepository chainRepository, AppAuth auth,
                               AuditService audit) {
        this.audit = audit;
        this.repository = repository;
        this.chainRepository = chainRepository;
        this.auth = auth;
    }

    @GetMapping("/{id}/alert-rule")
    public AlertRuleView get(@PathVariable Long id) {
        Chain chain = findChain(id);
        auth.assertDroit(chain, TypeDroit.ALERTE, ActionDroit.READ);
        return repository.findById(id).map(AlertRuleView::of)
                .orElseGet(() -> AlertRuleView.sansRegle(id));
    }

    @PutMapping("/{id}/alert-rule")
    @Transactional
    public AlertRuleView put(@PathVariable Long id, @RequestBody AlertRuleRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        // la règle fait partie de la conception de la chaîne : verrou de la chaîne d'abord, puis version incrémentée
        Chain chain = chainRepository.lockById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
        auth.assertDroit(chain, TypeDroit.ALERTE, ActionDroit.WRITE);
        BigDecimal facteur = ReglesDAlerte.validerFacteur(req.overrunFactor());
        String webhook = ReglesDAlerte.validerWebhook(req.webhookUrl());
        AlertRule r = repository.findById(id).orElseGet(AlertRule::new);
        boolean existait = r.getChainId() != null;
        ReglesDAlerte.Etat avant = ReglesDAlerte.Etat.de(r);
        r.setChainId(id);
        r.setOnFailure(Boolean.TRUE.equals(req.onFailure()));
        r.setOnOverrun(Boolean.TRUE.equals(req.onOverrun()));
        r.setOverrunFactor(facteur);
        r.setWebhookUrl(webhook);
        AlertRule saved = repository.save(r);
        chainRepository.bumpVersion(id);
        String details = avant.differences(ReglesDAlerte.Etat.de(saved));
        audit.record("UPDATE_ALERT_RULE", "chain " + id, OperatorIdentity.resolve(who),
                (existait ? "règle d'alerte modifiée : " : "règle d'alerte créée : ") + details);
        return AlertRuleView.of(saved);
    }

    private Chain findChain(Long id) {
        return chainRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }
}
