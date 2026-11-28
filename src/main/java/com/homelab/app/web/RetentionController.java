package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.PurgeRetention;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Rétention des données : réglages, dernier passage et passage immédiat (droit global ADMINISTRATION). */
@Tag(name = "Administration", description = "Profils, droits, utilisateurs, rétention et limites de productions")
@RestController
@RequestMapping("/api/v1/admin/retention")
public class RetentionController {

    public record Reglages(boolean automatique, int productionsJours, int logsJours, int auditJours, int propositionsJours,
                           int lotTaille, int maxLotsParPassage, long intervalleMinutes) {
    }

    public record Vue(Reglages reglages, PurgeRetention.Passage dernierPassage) {
    }

    private final PurgeRetention purge;
    private final SchedulerProperties proprietes;
    private final AppAuth auth;
    private final AuditService audit;

    public RetentionController(PurgeRetention purge, SchedulerProperties proprietes, AppAuth auth, AuditService audit) {
        this.purge = purge;
        this.proprietes = proprietes;
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping
    public Vue lire() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.READ);
        SchedulerProperties.Retention r = proprietes.getRetention();
        return new Vue(new Reglages(r.isEnabled(), r.getProductionsJours(), r.getLogsJours(), r.getAuditJours(),
                r.getPropositionsJours(), r.getLotTaille(), r.getMaxLotsParPassage(), r.getIntervalleMinutes()),
                purge.dernierPassage());
    }

    @PostMapping("/run")
    public PurgeRetention.Passage lancer() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        PurgeRetention.Passage p = purge.executer(PurgeRetention.MANUEL);
        if (p == null) {
            throw new ConflictException("Un passage de rétention est déjà en cours sur cette instance");
        }
        audit.record("PURGE_RETENTION", "retention", auth.operatorName(), String.format(
                "productions=%d runs=%d sorties=%d audit=%d propositions=%d erreurs=%d",
                p.productions(), p.runs(), p.sorties(), p.audit(), p.propositions(), p.erreurs()));
        return p;
    }
}
