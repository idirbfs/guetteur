package com.homelab.app.web;

import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Chain;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.scheduler.AuditService;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.net.URI;

/**
 * Règle d'alerte d'une chaîne. GET renvoie la règle ({@code configured = true}), ou, s'il n'y en a pas
 * et sans la créer, le comportement effectif d'une chaîne sans règle ({@code configured = false}) :
 * échecs notifiés au webhook global ({@code onFailure = true}), pas d'alerte de dépassement.
 * PUT crée ou remplace la règle.
 */
@RestController
@RequestMapping({"/api/v1/chains", "/api/chains"})
public class AlertRuleController {

    static final BigDecimal FACTEUR_MIN = new BigDecimal("1.0");
    static final BigDecimal FACTEUR_MAX = new BigDecimal("100.0");
    static final int URL_MAX = 500;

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
        auth.assertRead(chain.getApplication());
        return repository.findById(id).map(AlertRuleView::of)
                .orElseGet(() -> AlertRuleView.sansRegle(id));
    }

    @PutMapping("/{id}/alert-rule")
    @Transactional
    public AlertRuleView put(@PathVariable Long id, @RequestBody AlertRuleRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        Chain chain = findChain(id);
        auth.assertOperate(chain.getApplication());
        BigDecimal facteur = validerFacteur(req.overrunFactor());
        String webhook = validerWebhook(req.webhookUrl());
        AlertRule r = repository.findById(id).orElseGet(AlertRule::new);
        // sans règle existante : valeurs par défaut de la création
        boolean existait = r.getChainId() != null;
        boolean ancienEchec = existait && r.isOnFailure();
        boolean ancienDepassement = existait && r.isOnOverrun();
        BigDecimal ancienFacteur = existait ? r.getOverrunFactor() : AlertRule.FACTEUR_PAR_DEFAUT;
        String ancienWebhook = existait ? r.getWebhookUrl() : null;
        r.setChainId(id);
        r.setOnFailure(Boolean.TRUE.equals(req.onFailure()));
        r.setOnOverrun(Boolean.TRUE.equals(req.onOverrun()));
        r.setOverrunFactor(facteur);
        r.setWebhookUrl(webhook);
        AlertRule saved = repository.save(r);
        String details = new AuditDiff()
                .champ("onFailure", ancienEchec, saved.isOnFailure())
                .champ("onOverrun", ancienDepassement, saved.isOnOverrun())
                .champ("overrunFactor", ancienFacteur, saved.getOverrunFactor())
                .champMasque("webhookUrl modifiée", ancienWebhook, saved.getWebhookUrl())
                .resume();
        audit.record("UPDATE_ALERT_RULE", "chain " + id, OperatorIdentity.resolve(who),
                (existait ? "règle d'alerte modifiée : " : "règle d'alerte créée : ") + details);
        return AlertRuleView.of(saved);
    }

    /** Facteur entre 1.0 et 100.0, au plus une décimale (colonne NUMERIC(4,1)) ; absent = 2.0. */
    static BigDecimal validerFacteur(BigDecimal facteur) {
        if (facteur == null) {
            return AlertRule.FACTEUR_PAR_DEFAUT;
        }
        if (facteur.compareTo(FACTEUR_MIN) < 0 || facteur.compareTo(FACTEUR_MAX) > 0) {
            throw new IllegalArgumentException("Le facteur de dépassement doit être compris entre 1.0 et 100.0");
        }
        if (facteur.stripTrailingZeros().scale() > 1) {
            throw new IllegalArgumentException("Le facteur de dépassement admet au plus une décimale");
        }
        return facteur.setScale(1);
    }

    /** Webhook vide = repli sur le webhook global ; sinon URL http(s) absolue d'au plus 500 caractères. */
    static String validerWebhook(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String u = url.trim();
        if (u.length() > URL_MAX) {
            throw new IllegalArgumentException("L'URL du webhook dépasse " + URL_MAX + " caractères");
        }
        URI uri;
        try {
            uri = new URI(u);
        } catch (Exception e) {
            throw new IllegalArgumentException("L'URL du webhook est invalide");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("L'URL du webhook doit être une adresse http(s) absolue");
        }
        return u;
    }

    private Chain findChain(Long id) {
        return chainRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }
}
