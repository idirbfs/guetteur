package com.homelab.app.execution.moteur;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.ActionProduction;
import com.homelab.app.execution.ActionRun;
import com.homelab.app.execution.ArchiveProductions;
import com.homelab.app.execution.BlocsIdentifiants;
import com.homelab.app.execution.shard.ShardRouter;
import org.springframework.beans.factory.annotation.Autowired;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.ProductionArchivee;
import com.homelab.app.execution.ResultatAction;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.Geste;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.web.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Actions de l'opérateur en mode redis : maintenir, libérer, sauter, arrêter, forcer OK, écrire un statut, reprendre, relancer,
 * arrêter une production. Elles agissent sur le magasin d'exécution (scripts atomiques), jamais sur les tables {@code run} et
 * {@code production} ; l'audit et les messages 400/409 sont ceux du mode postgres. {@code OperatorService} délègue ici en tête de
 * chaque méthode (appelée dans sa transaction : verrou de la chaîne, audit et événements temps réel après commit).
 *
 * <p>Une production archivée (absente du magasin) est rechargée depuis l'archive avant l'action ; si l'action est refusée, elle
 * est retirée du magasin (rien à archiver de nouveau). Verrou : ligne {@code chain} d'abord, puis le magasin.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class OperateursRedis {

    private static final Logger log = LoggerFactory.getLogger(OperateursRedis.class);

    private final MagasinExecutions magasin;
    private final ArchiveProductions archive;
    private final SourceConfiguration source;
    private final ChainRepository chaines;
    private final ChainStepRepository etapes;
    private final AuditService audit;
    private final ClockService clock;
    private final PublicateurTempsReel temps;
    private final BlocsIdentifiants blocs;
    private final SchedulerMetrics metrics;
    private final ShardRouter router;
    private final Map<JobType, RunExecutor> executeurs = new EnumMap<>(JobType.class);
    /** Moteur (lancement sans prérequis) : lu à l'usage, il dépend lui-même de beans que ce composant fournit au web. */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<MoteurRedis> moteur;

    public OperateursRedis(MagasinExecutions magasin, ArchiveProductions archive, SourceConfiguration source,
                           ChainRepository chaines, ChainStepRepository etapes, AuditService audit, ClockService clock,
                           PublicateurTempsReel temps, BlocsIdentifiants blocs, SchedulerMetrics metrics,
                           Collection<RunExecutor> executeurs) {
        this(magasin, archive, source, chaines, etapes, audit, clock, temps, blocs, metrics, executeurs,
                new ShardRouter(1));
    }

    @Autowired
    public OperateursRedis(MagasinExecutions magasin, ArchiveProductions archive, SourceConfiguration source,
                           ChainRepository chaines, ChainStepRepository etapes, AuditService audit, ClockService clock,
                           PublicateurTempsReel temps, BlocsIdentifiants blocs, SchedulerMetrics metrics,
                           Collection<RunExecutor> executeurs, ShardRouter router) {
        this.router = router;
        this.magasin = magasin;
        this.archive = archive;
        this.source = source;
        this.chaines = chaines;
        this.etapes = etapes;
        this.audit = audit;
        this.clock = clock;
        this.temps = temps;
        this.blocs = blocs;
        this.metrics = metrics;
        executeurs.forEach(e -> this.executeurs.put(e.type(), e));
    }

    /** Production visée par l'action : chaîne verrouillée, et vrai si la production vient d'être rechargée depuis l'archive. */
    private record Ctx(long productionId, Chain chaine, boolean rechargee) {
    }

    // ---- Résolution ----

    /** Production d'un run, dans le magasin puis l'archive (404 si inconnu). */
    public long productionDuRun(long runId) {
        java.util.OptionalLong p = magasin.localiserRun(runId);
        if (p.isEmpty()) {
            p = archive.productionDuRun(runId);
        }
        return p.orElseThrow(() -> new ResourceNotFoundException("Run introuvable : " + runId));
    }

    private long chaineIdDeLaProduction(long productionId) {
        return magasin.production(productionId).map(EtatProduction::chaineId)
                .or(() -> archive.lire(productionId).map(a -> a.production().chaineId()))
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
    }

    /** Chaîne d'un run (contrôle de droit de la couche web). */
    public Chain chaineDuRun(long runId) {
        return chaine(chaineIdDeLaProduction(productionDuRun(runId)));
    }

    /** Chaîne d'une production (contrôle de droit de la couche web). */
    public Chain chaineDeLaProduction(long productionId) {
        return chaine(chaineIdDeLaProduction(productionId));
    }

    private Chain chaine(long chaineId) {
        return chaines.findById(chaineId).orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chaineId));
    }

    /** Verrouille la chaîne puis recharge la production archivée si besoin ; l'action s'exécute sous ce contexte. */
    private <T> T agir(long productionId, Function<Ctx, T> action) {
        long chaineId = chaineIdDeLaProduction(productionId);
        Chain chaine = chaines.lockById(chaineId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chaineId));
        boolean rechargee = false;
        if (magasin.production(productionId).isEmpty()) {
            ProductionArchivee a = archive.lire(productionId)
                    .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
            rechargee = magasin.recharger(a);
        }
        Ctx ctx = new Ctx(productionId, chaine, rechargee);
        boolean fait = false;
        try {
            T resultat = action.apply(ctx);
            fait = true;
            return resultat;
        } finally {
            if (rechargee) {
                if (fait) {
                    archive.marquerReactivee(productionId);
                } else {
                    magasin.retirerRechargee(productionId); // action refusée : rien à archiver de nouveau
                }
            }
        }
    }

    // ---- Entités renvoyées (jamais persistées) ----

    private Run entite(Ctx ctx, long runId) {
        EtatProduction p = magasin.production(ctx.productionId()).orElseThrow();
        EtatRun e = magasin.run(ctx.productionId(), runId)
                .orElseThrow(() -> new ResourceNotFoundException("Run introuvable : " + runId));
        Run run = source.construireRun(p, e);
        run.setAttempt(e.tentative());
        run.setDetails(e.details());
        run.setExitCode(e.code());
        run.setStartedAt(e.debut());
        run.setEndedAt(e.fin());
        run.getProduction().setStatus(p.statut());
        return run;
    }

    private Production entite(Ctx ctx) {
        EtatProduction p = magasin.production(ctx.productionId()).orElseThrow();
        Production production = new Production();
        production.setId(p.id());
        production.setChain(ctx.chaine());
        production.setDateProduction(p.date());
        production.setOccurrence(p.occurrence());
        production.setStatus(p.statut());
        production.setEnErreur(magasin.enErreur(p.id()));
        production.setMessageErreur(magasin.messageErreur(p.id()).orElse(null));
        return production;
    }

    private void annoncerRun(Ctx ctx, long runId) {
        magasin.run(ctx.productionId(), runId).ifPresent(r -> temps.publier(EvenementTempsReel.run(ctx.chaine().getId(),
                ctx.productionId(), runId, r.statut().name(), ctx.chaine().getEnvironmentCode())));
    }

    private void annoncerProduction(Ctx ctx) {
        magasin.production(ctx.productionId()).ifPresent(p -> temps.publier(EvenementTempsReel.production(ctx.chaine().getId(),
                p.id(), p.statut().name(), ctx.chaine().getEnvironmentCode())));
    }

    /** Audit d'un geste : contexte de la chaîne, run, production et motif dans leurs colonnes (journal, #266). */
    private void tracer(Ctx ctx, String action, String cible, Geste geste, String details, Long runId) {
        audit.record(action, cible, geste.who(), details,
                new AuditService.Contexte(ctx.chaine().getEnvironmentCode(), ctx.chaine().getId()),
                AuditService.Exploitation.geste(runId, ctx.productionId(), geste.motif()));
    }

    private ResultatAction surRun(Ctx ctx, long runId, ActionRun action, RunStatus cible, String trace, Geste geste,
                                  Function<ResultatAction, RuntimeException> refus) {
        RunStatus attendu = geste.strict() ? RunStatus.valueOf(geste.statutAttendu()) : null;
        ResultatAction r = magasin.agirSurRun(ctx.productionId(), runId, action, cible, trace, clock.now(), attendu);
        if (r.code() == ResultatAction.Code.ABSENTE) {
            throw new ResourceNotFoundException("Run introuvable : " + runId);
        }
        if (!r.faite()) {
            geste.verifier(r.avantRun(), "Le run " + runId);
            throw refus.apply(r);
        }
        return r;
    }

    // ---- Actions sur un run ----

    public Run maintenir(long runId, Geste geste) {
        String who = geste.who();
        return agir(productionDuRun(runId), ctx -> {
            surRun(ctx, runId, ActionRun.MAINTENIR, null, null, geste, r -> new RequeteInvalide(
                    "Le maintien n'est possible que sur les runs WAITING/PENDING (statut actuel : " + r.avantRun() + ")"));
            tracer(ctx, "HOLD_RUN", "run " + runId, geste, null, runId);
            annoncerRun(ctx, runId);
            return entite(ctx, runId);
        });
    }

    public Run liberer(long runId, Geste geste) {
        String who = geste.who();
        return agir(productionDuRun(runId), ctx -> {
            surRun(ctx, runId, ActionRun.LIBERER, null, null, geste, r -> new RequeteInvalide(
                    "Seuls les runs HELD peuvent être libérés (statut actuel : " + r.avantRun() + ")"));
            tracer(ctx, "RELEASE_RUN", "run " + runId, geste, null, runId);
            annoncerRun(ctx, runId);
            return entite(ctx, runId);
        });
    }

    public Run sauter(long runId, Geste geste) {
        String who = geste.who();
        return agir(productionDuRun(runId), ctx -> {
            ResultatAction res = surRun(ctx, runId, ActionRun.SAUTER, null,
                    "sauté par l'opérateur " + who + " le " + clock.now(), geste, r -> new ConflictException(
                            "Saut impossible : seul un run WAITING, PENDING ou HELD peut être sauté (run " + runId
                                    + " au statut " + r.avantRun() + ")"));
            tracer(ctx, "SKIP_RUN", "run " + runId, geste, "statut précédent : " + res.avantRun(), runId);
            log.info("Run {} sauté par {} (précédemment {})", runId, who, res.avantRun());
            annoncerRun(ctx, runId);
            annoncerProduction(ctx);
            return entite(ctx, runId);
        });
    }

    public Run arreter(long runId, Geste geste) {
        String who = geste.who();
        return agir(productionDuRun(runId), ctx -> {
            boolean tue = arreterExecution(ctx, runId);
            surRun(ctx, runId, ActionRun.ARRETER, null, "ABORTED par opérateur" + (tue ? " (process tué)" : ""), geste,
                    r -> new ConflictException("Arrêt impossible : le run " + runId + " s'est terminé entre-temps"));
            metrics.runAborted();
            tracer(ctx, "ABORT_RUN", "run " + runId, geste, tue ? "process interrompu réellement" : null, runId);
            log.info("Run {} ABORTED par {} (killed={})", runId, who, tue);
            annoncerRun(ctx, runId);
            return entite(ctx, runId);
        });
    }

    /** Interrompt réellement l'exécution d'un run RUNNING (l'exécuteur ne fait rien si rien ne tourne). */
    private boolean arreterExecution(Ctx ctx, long runId) {
        EtatRun lu = magasin.run(ctx.productionId(), runId).orElse(null);
        RunExecutor executeur = lu == null ? null : executeurs.get(lu.type());
        if (lu == null || executeur == null || lu.statut() != RunStatus.RUNNING) {
            return false;
        }
        return executeur.abort(source.construireRun(magasin.production(ctx.productionId()).orElseThrow(), lu));
    }

    public Run forcerOk(long runId, Geste geste) {
        String who = geste.who();
        return agir(productionDuRun(runId), ctx -> {
            ResultatAction res = surRun(ctx, runId, ActionRun.FORCER_OK, null, "forcé par " + who + " le " + clock.now(), geste,
                    r -> new ConflictException("Forçage impossible : seul un run DONE_KO ou ABORTED peut être forcé OK"
                            + " (run " + runId + " au statut " + r.avantRun() + ")"));
            tracer(ctx, "FORCE_OK_RUN", "run " + runId, geste, "statut précédent : " + res.avantRun(), runId);
            log.info("Run {} forcé OK par {} (précédemment {})", runId, who, res.avantRun());
            annoncerRun(ctx, runId);
            annoncerProduction(ctx);
            return entite(ctx, runId);
        });
    }

    /**
     * Relance d'un run : il repart comme neuf (WAITING, il attend ses dépendances), la production close est rouverte. Un run
     * RUNNING est refusé (409) ; le statut lu est exigé par le script, si bien qu'un run parti entre-temps n'est pas touché.
     */
    public Run relancerRun(long runId, Geste geste) {
        return agir(productionDuRun(runId), ctx -> {
            RunStatus lu = magasin.run(ctx.productionId(), runId).map(EtatRun::statut)
                    .orElseThrow(() -> new ResourceNotFoundException("Run introuvable : " + runId));
            geste.verifier(lu, "Le run " + runId);
            if (lu == RunStatus.RUNNING) {
                throw ConflictException.etatChange("Relance impossible : le run " + runId + " est en cours d'exécution,"
                        + " arrêtez-le d'abord");
            }
            Geste strict = new Geste(geste.who(), geste.motif(), lu.name());
            surRun(ctx, runId, ActionRun.DEFINIR, RunStatus.WAITING, "relancé par " + geste.who() + " le " + clock.now(),
                    strict, r -> ConflictException.etatChange("Le run " + runId + " a changé d'état entre-temps"));
            tracer(ctx, "RERUN_RUN", "production " + ctx.productionId(), geste, "run " + runId, runId);
            log.info("Relance du run {} par {} (précédemment {})", runId, geste.who(), lu);
            annoncerRun(ctx, runId);
            annoncerProduction(ctx);
            return entite(ctx, runId);
        });
    }

    /**
     * Lancer sans attendre (#265) : un run WAITING part sans que ses prérequis soient évalués (voir
     * {@link MoteurRedis#lancerSansPrerequis}). Refusé (409) pour un autre statut et pour les étapes que le moteur évalue seul
     * (porte, erreur d'application).
     */
    public Run lancerMaintenant(long runId, Geste geste) {
        return agir(productionDuRun(runId), ctx -> {
            EtatRun lu = magasin.run(ctx.productionId(), runId)
                    .orElseThrow(() -> new ResourceNotFoundException("Run introuvable : " + runId));
            geste.verifier(lu.statut(), "Le run " + runId);
            if (lu.type() == JobType.GATE || lu.type() == JobType.ERREUR_APPLICATION) {
                throw ConflictException.etatChange("Une porte ou une erreur d'application ne se lance pas : le moteur l'évalue");
            }
            if (lu.statut() != RunStatus.WAITING) {
                throw ConflictException.etatChange("Lancement impossible : seul un run WAITING se lance sans attendre (run "
                        + runId + " au statut " + lu.statut() + ")");
            }
            MoteurRedis m = moteur == null ? null : moteur.getIfAvailable();
            if (m == null || !m.lancerSansPrerequis(ctx.productionId(), runId, clock.now())) {
                throw ConflictException.etatChange("Le run " + runId + " a changé d'état entre-temps");
            }
            tracer(ctx, "START_RUN_NOW", "run " + runId, geste, "prérequis ignorés", runId);
            log.info("Run {} lancé sans attendre ses prérequis par {}", runId, geste.who());
            annoncerRun(ctx, runId);
            return entite(ctx, runId);
        });
    }

    public Run definirStatut(long runId, RunStatus cible, String who) {
        if (cible != RunStatus.DONE_OK && cible != RunStatus.DONE_KO && cible != RunStatus.RUNNING
                && cible != RunStatus.WAITING) {
            throw new RequeteInvalide("Statut non modifiable : " + cible
                    + " (valeurs permises : DONE_OK, DONE_KO, RUNNING, WAITING)");
        }
        return agir(productionDuRun(runId), ctx -> {
            if (cible != RunStatus.RUNNING) {
                arreterExecution(ctx, runId); // arrêt réel tenté, le statut choisi n'est pas modifié par l'arrêt
            }
            ResultatAction res = surRun(ctx, runId, ActionRun.DEFINIR, cible, "Statut forcé à " + cible + " par " + who, Geste.de(who),
                    r -> new ConflictException("Le run " + runId + " a changé d'état entre-temps"));
            if (res.touches() > 0) {
                tracer(ctx, "RUN_STATUS_SET", "run " + runId, Geste.de(who), res.avantRun() + " → " + cible, runId);
                log.info("Statut du run {} forcé de {} à {} par {}", runId, res.avantRun(), cible, who);
                annoncerRun(ctx, runId);
                annoncerProduction(ctx);
            }
            return entite(ctx, runId);
        });
    }

    // ---- Actions sur une production ----

    private static long enEchec(List<EtatRun> runs) {
        return runs.stream().filter(r -> r.statut() == RunStatus.DONE_KO || r.statut() == RunStatus.ABORTED).count();
    }

    public Production reprendre(long productionId, Geste geste) {
        String who = geste.who();
        return agir(productionId, ctx -> {
            // production close : seuls les opérateurs la modifient, et ils sont sérialisés par le verrou de la chaîne
            geste.verifier(magasin.production(productionId).map(EtatProduction::statut).orElse(null),
                    "La production " + productionId);
            long enEchec = enEchec(magasin.runs(productionId));
            ResultatAction res = magasin.agirSurProduction(productionId, ActionProduction.REPRENDRE, null, clock.now(), 0, List.of());
            switch (res.code()) {
                case RUN_EN_COURS -> throw new ConflictException("Reprise impossible : un run de la production " + productionId
                        + " est en cours d'exécution");
                case PRODUCTION_REFUSEE -> {
                    if (res.statutProduction() == ProductionStatus.PENDING || res.statutProduction() == ProductionStatus.RUNNING) {
                        throw new ConflictException("Reprise impossible : la production " + productionId + " est encore "
                                + res.statutProduction() + " ; attendre la fin de la production avant de la reprendre");
                    }
                    throw new ConflictException("Reprise impossible : seule une production DONE_KO ou ABORTED peut être"
                            + " reprise (production " + productionId + " au statut " + res.statutProduction() + ")");
                }
                case RIEN_A_REPRENDRE -> throw new ConflictException("Reprise impossible : aucun run en échec dans la production "
                        + productionId + " (statut " + res.statutProduction() + ")");
                case ABSENTE -> throw new ResourceNotFoundException("Production introuvable : " + productionId);
                default -> {
                }
            }
            tracer(ctx, "RESUME_PRODUCTION", "production " + productionId, geste,
                    res.touches() + " run(s) repris dont " + enEchec + " en échec", null);
            log.info("Reprise de la production {} par {} : {} run(s) remis en WAITING", productionId, who, res.touches());
            annoncerProduction(ctx);
            return entite(ctx);
        });
    }

    public Production relancer(long productionId, String who) {
        return agir(productionId, ctx -> {
            List<EtatRun> actuels = magasin.runs(productionId);
            // le verrou précis de l'agent (lot 13) remplacera ce refus ; ici, tout run AGENT en cours bloque la relance
            actuels.stream().filter(r -> r.type() == JobType.AGENT && r.statut() == RunStatus.RUNNING).findFirst()
                    .ifPresent(r -> {
                        throw new ConflictException("Relance impossible : un script tourne encore sur un agent (run "
                                + r.id() + "), arrêtez d'abord le run");
                    });
            // les étapes ajoutées à la chaîne depuis la création de la production n'ont pas de run : on les crée
            Set<Long> avecRun = new HashSet<>();
            actuels.forEach(r -> avecRun.add(r.etapeId()));
            List<EtatRun> nouveaux = new ArrayList<>();
            for (ChainStep etape : etapes.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(ctx.chaine().getId())) {
                if (!avecRun.contains(etape.getId())) {
                    long idRun = blocs.prochainRun(router.shardDe(productionId), router.shards());
                    nouveaux.add(new EtatRun(idRun, productionId, etape.getId(), etape.getJob().getId(),
                            etape.getJob().getType(), RunStatus.WAITING, 0, null, null, null, null, null, false, null));
                    log.info("Run créé pour la nouvelle étape {} (production {})", etape.getName(), productionId);
                }
            }
            int version = ctx.chaine().getVersion() == null ? 0 : ctx.chaine().getVersion().intValue();
            ResultatAction res = magasin.agirSurProduction(productionId, ActionProduction.RELANCER, null, clock.now(), version,
                    nouveaux);
            if (res.code() == ResultatAction.Code.ABSENTE) {
                throw new ResourceNotFoundException("Production introuvable : " + productionId);
            }
            tracer(ctx, "RERUN_PRODUCTION", "production " + productionId, Geste.de(who), null, null);
            log.info("Relance complète de la production {}", productionId);
            annoncerProduction(ctx);
            return entite(ctx);
        });
    }

    public Production arreterProduction(long productionId, String who) {
        return agir(productionId, ctx -> {
            for (EtatRun r : magasin.runs(productionId)) {
                arreterExecution(ctx, r.id());
            }
            ResultatAction res = magasin.agirSurProduction(productionId, ActionProduction.ARRETER, "ABORTED par opérateur",
                    clock.now(), 0, List.of());
            if (res.code() == ResultatAction.Code.ABSENTE) {
                throw new ResourceNotFoundException("Production introuvable : " + productionId);
            }
            if (!res.faite()) {
                throw new ConflictException("Arrêt impossible : la production " + productionId + " est déjà terminée (statut "
                        + res.statutProduction() + ")");
            }
            for (int i = 0; i < res.touches(); i++) {
                metrics.runAborted();
            }
            tracer(ctx, "ABORT_PRODUCTION", "production " + productionId, Geste.de(who), null, null);
            log.info("Production {} ABORTED par {}", productionId, who);
            annoncerProduction(ctx);
            return entite(ctx);
        });
    }
}
