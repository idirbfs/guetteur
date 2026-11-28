package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.instance.InstancesServeur;
import com.homelab.app.repository.EngineLeaseRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Instances du serveur (spec arrêt propre §2) : liste (leader, état, runs locaux en cours) et vidange manuelle. La demande
 * est écrite en base et appliquée par l'instance visée à son battement (quelques secondes) : la réponse rend l'état
 * demandé, pas encore l'état atteint.
 */
@Tag(name = "Exploitation", description = "Compteurs d'exploitation, planning et simulation, vidange des instances")
@RestController
@RequestMapping("/api/v1/instances")
public class InstanceController {

    public record InstanceView(String id, String pod, boolean leader, boolean vivante, InstancesServeur.Etat etat,
                               Instant demarreeLe, Instant battementLe, Instant vidangeDepuis, long runsEnCours) {
    }

    private final InstancesServeur instances;
    private final EngineLeaseRepository leases;
    private final AuditService audit;
    private final AppAuth auth;

    public InstanceController(InstancesServeur instances, EngineLeaseRepository leases, AuditService audit, AppAuth auth) {
        this.instances = instances;
        this.leases = leases;
        this.audit = audit;
        this.auth = auth;
    }

    /** Instances connues (vivantes et récemment arrêtées), la plus récente d'abord. */
    @GetMapping
    public List<InstanceView> lister() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.READ);
        Instant maintenant = Instant.now();
        String leader = leases.findByLeaseName(LeaseService.ENGINE_TICK)
                .filter(l -> l.getExpiresAt() != null && l.getExpiresAt().isAfter(maintenant))
                .map(l -> l.getHolder()).orElse(null);
        Map<String, Long> runs = instances.runsEnCours();
        return instances.lister().stream()
                .map(i -> new InstanceView(i.id(), i.pod(), i.id().equals(leader), instances.vivante(i), i.etat(),
                        i.demarreeLe(), i.battementLe(), i.vidangeDepuis(), runs.getOrDefault(i.id(), 0L)))
                .toList();
    }

    /** Vidange manuelle : 409 si l'instance n'est pas active, ou si aucune autre instance active ne prendrait le relais. */
    @PostMapping("/{id}/vidange")
    public InstanceView vidanger(@PathVariable String id,
                                 @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        trouver(id);
        if (!instances.autreInstanceActive(id)) {
            throw new ConflictException("Aucune autre instance active : vider celle-ci arrêterait l'ordonnancement");
        }
        if (!instances.demanderVidange(id)) {
            throw new ConflictException("L'instance " + id + " n'est pas active (déjà en vidange ou arrêtée)");
        }
        audit.record("DRAIN_INSTANCE", "instance " + id, OperatorIdentity.resolve(who), "vidange de l'instance demandée");
        return vue(id);
    }

    /** Annule une vidange manuelle (demandée, en cours ou terminée) : l'instance reprend le travail. */
    @PostMapping("/{id}/reprendre")
    public InstanceView reprendre(@PathVariable String id,
                                  @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        trouver(id);
        if (!instances.demanderReprise(id)) {
            throw new ConflictException("L'instance " + id + " n'est pas en vidange (ou est arrêtée)");
        }
        audit.record("RESUME_INSTANCE", "instance " + id, OperatorIdentity.resolve(who), "reprise de l'instance demandée");
        return vue(id);
    }

    private InstancesServeur.Instance trouver(String id) {
        return instances.lister().stream().filter(i -> i.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Instance introuvable : " + id));
    }

    private InstanceView vue(String id) {
        return lister().stream().filter(v -> v.id().equals(id)).findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Instance introuvable : " + id));
    }
}
