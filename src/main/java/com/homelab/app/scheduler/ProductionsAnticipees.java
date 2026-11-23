package com.homelab.app.scheduler;

import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.SautEtapePrevu;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.SautEtapePrevuRepository;
import com.homelab.app.web.ConflictException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Annulation des productions anticipées (créées avant l'instant de leur créneau) quand la conception de leur chaîne change.
 * <p>
 * Une production anticipée est {@code PENDING}, a tous ses runs {@code WAITING} (ou {@code SKIPPED} par saut prévu) et un
 * {@code scheduledAt} futur : rien n'a démarré, il n'y a donc rien à défaire. Elle est SUPPRIMÉE (runs puis production), pas
 * passée en ABORTED : une production ABORTED resterait la « production existante » de la date et empêcherait le moteur de
 * recréer celle du créneau avec la nouvelle conception (CRON : une seule par date ; CYCLIC : le rang d'occurrence avancerait).
 * La marque {@code last_fired_at} des déclencheurs de la chaîne est ramenée à maintenant : le tick suivant (ou le réveil)
 * réévalue les créneaux à venir avec la conception publiée.
 * <p>
 * Appelée à chaque {@code ChainRepository.bumpVersion / compareAndBump} (voir {@link AnnulationAnticipeesParAspect}) : toute
 * modification d'un élément rattaché à une chaîne la bumpe, donc l'annule. Ordre de verrous : ligne {@code chain} d'abord,
 * puis (chaînes aval d'un lien, dans l'ordre du graphe) productions et runs.
 */
@Service
public class ProductionsAnticipees {

    private static final Logger log = LoggerFactory.getLogger(ProductionsAnticipees.class);

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final ChainRepository chainRepository;
    private final ChainLinkRepository linkRepository;
    private final JobTriggerRepository triggerRepository;
    private final SautEtapePrevuRepository sautsPrevus;
    private final ClockService clock;
    private final AuditService audit;
    private final SchedulerMetrics metrics;

    public ProductionsAnticipees(ProductionRepository productionRepository, RunRepository runRepository,
                                 ChainRepository chainRepository, ChainLinkRepository linkRepository,
                                 JobTriggerRepository triggerRepository, SautEtapePrevuRepository sautsPrevus,
                                 ClockService clock, AuditService audit, SchedulerMetrics metrics) {
        this.sautsPrevus = sautsPrevus;
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.chainRepository = chainRepository;
        this.linkRepository = linkRepository;
        this.triggerRepository = triggerRepository;
        this.clock = clock;
        this.audit = audit;
        this.metrics = metrics;
    }

    /** Une production est anticipée tant que son créneau est dans le futur. */
    public static boolean estAnticipee(Production p, Instant maintenant) {
        return p.getScheduledAt() != null && p.getScheduledAt().isAfter(maintenant);
    }

    /**
     * Supprime les productions anticipées de la chaîne et celles de ses chaînes aval créées par lien (sans déclencheur propre),
     * puis ramène la marque des déclencheurs. Sans effet (une requête) quand il n'y en a pas.
     *
     * @return nombre de productions supprimées
     */
    @Transactional
    public int annulerPourChaine(Long chaineId) {
        Instant maintenant = clock.now();
        // chaîne d'abord : sérialise avec le tick (création des productions) et les publications
        chainRepository.lockById(chaineId);
        // marque ramenée même sans production à supprimer : un créneau anticipé écarté (calendrier fermé...) doit être réévalué
        triggerRepository.reculerMarque(TargetType.CHAIN, chaineId, maintenant);
        List<Production> anticipees = productionRepository.anticipeesDeLaChaine(chaineId, maintenant);
        if (anticipees.isEmpty()) {
            return 0;
        }
        List<Production> aSupprimer = new ArrayList<>(anticipees);
        // les productions créées par lien en aval portent le même créneau : sans leur source elles attendraient en vain
        Set<Long> visitees = new HashSet<>(Set.of(chaineId));
        for (Production source : anticipees) {
            collecterAval(chaineId, source, maintenant, visitees, aSupprimer);
        }
        int supprimees = 0;
        for (Production p : aSupprimer) {
            if (supprimer(p)) {
                supprimees++;
            }
        }
        if (supprimees > 0) {
            metrics.anticipeesAnnulees(supprimees);
            audit.record("CANCEL_ANTICIPATED_PRODUCTIONS", "chain " + chaineId, "système",
                    supprimees + " production(s) anticipée(s) annulée(s) : la conception de la chaîne a changé avant leur créneau");
            log.info("Chaîne {} : {} production(s) anticipée(s) annulée(s) (conception modifiée avant le créneau)", chaineId, supprimees);
        }
        return supprimees;
    }

    private void collecterAval(Long chaineId, Production source, Instant maintenant, Set<Long> visitees, List<Production> sortie) {
        for (ChainLink lien : linkRepository.findByFromChainId(chaineId)) {
            Long cible = lien.getToChainId();
            boolean aSesDeclencheurs = triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, cible).stream()
                    .anyMatch(t -> Boolean.TRUE.equals(t.getEnabled()) && t.getScheduleType() != ScheduleType.MANUAL
                            && t.getScheduleType() != ScheduleType.WEBHOOK);
            if (aSesDeclencheurs || !visitees.add(cible)) {
                continue;
            }
            chainRepository.lockById(cible);
            productionRepository.findByChainIdAndDateProductionAndOccurrence(cible, source.getDateProduction(), source.getOccurrence())
                    .filter(p -> estAnticipee(p, maintenant) && p.getStatus() == com.homelab.app.domain.ProductionStatus.PENDING)
                    .ifPresent(sortie::add);
            collecterAval(cible, source, maintenant, visitees, sortie);
        }
    }

    /** Supprime les runs non démarrés puis la production ; false si elle a démarré entre-temps (rien n'est alors supprimé). */
    private boolean supprimer(Production p) {
        List<Run> runs = runRepository.findByProductionId(p.getId());
        int total = runs.size();
        if (p.getOccurrence() == 0) {
            // un saut prévu est consommé à la création de la production : on le rend, la production recréée sautera l'étape
            for (Run r : runs) {
                if (r.isSkippedByOperator() && r.getChainStep() != null
                        && !sautsPrevus.existsByChainStepIdAndDateProduction(r.getChainStep().getId(), p.getDateProduction())) {
                    sautsPrevus.save(new SautEtapePrevu(r.getChainStep().getId(), p.getDateProduction(), "restauré (annulation anticipée)"));
                }
            }
        }
        int supprimes = runRepository.supprimerNonDemarres(p.getId(), List.of(RunStatus.WAITING, RunStatus.SKIPPED));
        if (supprimes == total) {
            productionRepository.supprimerVariablesDeLaProduction(p.getId()); // plus de cascade (V49)
            productionRepository.detacherWebhooksDeLaProduction(p.getId());
        }
        if (supprimes != total || productionRepository.supprimerSiEnAttente(p.getId()) == 0) {
            // un run a déjà quitté WAITING (créneau atteint pendant l'opération) : la production est en cours, la transaction
            // appelante doit être annulée pour ne pas la laisser amputée
            throw new ConflictException("La production " + p.getId() + " a démarré pendant l'annulation des productions anticipées ; réessayer");
        }
        return true;
    }
}
