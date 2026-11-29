package com.homelab.app.scheduler;

import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Job;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import com.homelab.app.domain.ChainStep;
import java.util.function.Function;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Actions opérateur sur les runs et productions :
 * relance, maintien (hold), libération, arrêt (abort réel).
 * Toute action est journalisée dans l'audit.
 */
@Service
public class OperatorService {

    private static final Logger log = LoggerFactory.getLogger(OperatorService.class);

    private final RunRepository runRepository;
    private final ProductionRepository productionRepository;
    private final ChainStepRepository stepRepository;
    private final ChainRepository chainRepository;
    private final RunScheduler runScheduler;
    private final RunStateService runState;
    private final AuditService audit;
    private final com.homelab.app.scheduler.SchedulerMetrics metrics;
    private final Map<JobType, RunExecutor> executors;
    private final ClockService clock;
    private final PublicateurTempsReel temps;
    private final AgentRepository agentRepository;
    private final com.homelab.app.repository.SautEtapePrevuRepository sautsPrevus;

    /** Actions de l'opérateur du mode redis : présentes seulement dans ce mode, elles remplacent l'accès aux tables run/production. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.OperateursRedis redis;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.creation.RegistreProductions registre;

    public OperatorService(RunRepository runRepository, ProductionRepository productionRepository,
                           ChainStepRepository stepRepository, ChainRepository chainRepository,
                           RunScheduler runScheduler, RunStateService runState, AuditService audit,
                           com.homelab.app.scheduler.SchedulerMetrics metrics,
                           java.util.List<RunExecutor> executorList, ClockService clock,
                           PublicateurTempsReel temps, AgentRepository agentRepository,
                           com.homelab.app.repository.SautEtapePrevuRepository sautsPrevus) {
        this.sautsPrevus = sautsPrevus;
        this.runRepository = runRepository;
        this.productionRepository = productionRepository;
        this.stepRepository = stepRepository;
        this.chainRepository = chainRepository;
        this.runScheduler = runScheduler;
        this.runState = runState;
        this.audit = audit;
        this.metrics = metrics;
        this.clock = clock;
        this.temps = temps;
        this.agentRepository = agentRepository;
        this.executors = executorList.stream()
                .collect(Collectors.toMap(RunExecutor::type, Function.identity()));
    }

    /** Relance un run : nouveau run identique dans la même production. */
    @Transactional
    public Run rerunRun(Long runId, String who) {
        return rerunRun(runId, Geste.de(who));
    }

    /** Relance d'un run (mode redis : le run repart comme neuf, voir {@code OperateursRedis.relancerRun}). */
    @Transactional
    public Run rerunRun(Long runId, Geste geste) {
        if (redis != null) {
            return redis.relancerRun(runId, geste);
        }
        String who = geste.who();
        verrouillerLaChaineDuRun(runId);
        Run source = findRun(runId);
        geste.verifier(source.getStatus(), "Le run " + runId);
        Long etapeId = source.getChainStep() == null ? null : source.getChainStep().getId();
        refuserSiRunAgentEnCours(source.getProduction().getId(),
                r -> etapeId == null ? r.getId().equals(runId)
                        : r.getChainStep() != null && etapeId.equals(r.getChainStep().getId()));
        Run fresh = new Run();
        fresh.setProduction(source.getProduction());
        fresh.setChainStep(source.getChainStep());
        fresh.setJob(source.getJob());
        fresh.setStatus(RunStatus.PENDING);
        fresh.setAttempt(0);
        fresh.setScheduledAt(source.getScheduledAt());
        Run saved = runRepository.save(fresh);
        wakeProduction(source.getProduction(), who, "RERUN_RUN", "run " + runId,
                AuditService.Exploitation.geste(runId, source.getProduction().getId(), geste.motif()));
        annoncerRun(source.getProduction(), saved);
        log.info("Relance du run {} -> nouveau run {}", runId, saved.getId());
        runScheduler.advanceAfterCommit();
        return saved;
    }

    /** Maintien : stoppe un run WAITING / PENDING (à l'exécuteur près). */
    @Transactional
    public Run holdRun(Long runId, String who) {
        return holdRun(runId, Geste.de(who));
    }

    @Transactional
    public Run holdRun(Long runId, Geste geste) {
        if (redis != null) {
            return redis.maintenir(runId, geste);
        }
        String who = geste.who();
        Run run = findRun(runId);
        geste.verifier(run.getStatus(), "Le run " + runId);
        if (run.getStatus() != RunStatus.WAITING && run.getStatus() != RunStatus.PENDING) {
            throw new RequeteInvalide(
                    "Le maintien n'est possible que sur les runs WAITING/PENDING (statut actuel : " + run.getStatus() + ")");
        }
        transiter(runId, run.getStatus(), RunStatus.HELD, null);
        tracer("HOLD_RUN", "run " + runId, geste, null, runId, run.getProduction().getId()); // l'événement temps réel part du CAS (aspect)
        runScheduler.advanceAfterCommit();
        return findRun(runId);
    }

    /**
     * Saut d'étape par l'opérateur : un run WAITING, PENDING ou HELD passe SKIPPED « sauté par l'opérateur ». Pour
     * les dépendances aval, ce saut compte comme une étape terminée avec succès (les successeurs ON_SUCCESS et ALWAYS
     * continuent, les ON_FAILURE ne sont pas joués), à la différence du SKIPPED de propagation. Le CAS et le marquage
     * sont dans la même transaction : le moteur ne voit jamais un SKIPPED transitoire. Un run déjà parti (RUNNING,
     * remis à un agent) ou terminé est refusé (409) ; un run en échec se traite par « forcer OK ».
     */
    @Transactional
    public Run skipRun(Long runId, String who) {
        return skipRun(runId, Geste.de(who));
    }

    @Transactional
    public Run skipRun(Long runId, Geste geste) {
        if (redis != null) {
            return redis.sauter(runId, geste);
        }
        String who = geste.who();
        verrouillerLaChaineDuRun(runId);
        Long productionId = findRun(runId).getProduction().getId();
        // verrou de ligne sur la production : sérialise le saut avec une reprise ou un forçage
        productionRepository.findByIdForUpdate(productionId)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
        Run run = findRun(runId);
        RunStatus avant = run.getStatus();
        geste.verifier(avant, "Le run " + runId);
        if (avant != RunStatus.WAITING && avant != RunStatus.PENDING && avant != RunStatus.HELD) {
            throw new ConflictException("Saut impossible : seul un run WAITING, PENDING ou HELD peut être sauté"
                    + " (run " + runId + " au statut " + avant + ")");
        }
        transiter(runId, avant, RunStatus.SKIPPED, clock.now());
        runRepository.marquerSautOperateur(runId);
        String trace = "sauté par l'opérateur " + who + " le " + clock.now();
        runRepository.updateDetails(runId,
                (run.getDetails() == null || run.getDetails().isBlank() ? "" : run.getDetails() + " | ") + trace);
        tracer("SKIP_RUN", "run " + runId, geste, "statut précédent : " + avant, runId, productionId);
        log.info("Run {} sauté par {} (précédemment {})", runId, who, avant);
        runScheduler.advanceAfterCommit();
        return findRun(runId);
    }

    /**
     * Prévoit le saut d'une étape pour une date de production à venir : à la création de la production de cette
     * date, le run de l'étape naît sauté par l'opérateur. Refusé (409) si la production existe déjà (sauter alors
     * son run) ou si l'étape est retirée. Idempotent : un saut déjà prévu est conservé.
     */
    @Transactional
    public com.homelab.app.domain.SautEtapePrevu prevoirSaut(Long stepId, java.time.LocalDate date, String who) {
        ChainStep step = findStep(stepId);
        chainRepository.lockById(step.getChain().getId());
        if (step.isRetired()) {
            throw new ConflictException("Saut prévu impossible : l'étape " + step.getName() + " est retirée");
        }
        if (registre != null ? registre.derniere(step.getChain().getId(), date).isPresent()
                : productionRepository.findByChainIdAndDateProduction(step.getChain().getId(), date).isPresent()) {
            throw new ConflictException("La production du " + date + " existe déjà : sauter directement le run de l'étape");
        }
        return sautsPrevus.findByChainStepIdOrderByDateProduction(stepId).stream()
                .filter(s -> s.getDateProduction().equals(date)).findFirst()
                .orElseGet(() -> {
                    var saut = sautsPrevus.save(new com.homelab.app.domain.SautEtapePrevu(stepId, date, who));
                    audit.record("PLAN_SKIP_STEP", "chain " + step.getChain().getId(), who,
                            "étape " + step.getName() + " sautée pour la date de production " + date);
                    return saut;
                });
    }

    /** Annule un saut prévu (404 s'il n'y en a pas). */
    @Transactional
    public void annulerSautPrevu(Long stepId, java.time.LocalDate date, String who) {
        ChainStep step = findStep(stepId);
        chainRepository.lockById(step.getChain().getId());
        if (sautsPrevus.consommer(stepId, date) != 1) {
            throw new ResourceNotFoundException("Aucun saut prévu pour l'étape " + stepId + " au " + date);
        }
        audit.record("CANCEL_SKIP_STEP", "chain " + step.getChain().getId(), who,
                "étape " + step.getName() + ", date de production " + date);
    }

    @Transactional(readOnly = true)
    public List<com.homelab.app.domain.SautEtapePrevu> sautsPrevus(Long stepId) {
        findStep(stepId);
        return sautsPrevus.findByChainStepIdOrderByDateProduction(stepId);
    }

    /** Chaîne d'un run, pour le contrôle de droit (le run peut ne vivre que dans le magasin d'exécution). */
    public com.homelab.app.domain.Chain chaineDuRun(Long runId) {
        return redis != null ? redis.chaineDuRun(runId) : findRun(runId).getProduction().getChain();
    }

    /** Production d'un run (magasin d'exécution ou base) ; 404 si le run est inconnu. */
    public long productionDuRun(Long runId) {
        return redis != null ? redis.productionDuRun(runId) : runRepository.findProductionIdById(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Run introuvable : " + runId));
    }

    /** Chaîne d'une production, pour le contrôle de droit. */
    public com.homelab.app.domain.Chain chaineDeLaProduction(Long productionId) {
        return redis != null ? redis.chaineDeLaProduction(productionId) : findProduction(productionId).getChain();
    }

    public ChainStep findStep(Long stepId) {
        return stepRepository.findById(stepId)
                .orElseThrow(() -> new ResourceNotFoundException("Étape introuvable : " + stepId));
    }

    /**
     * Lancer sans attendre (#265) : un run WAITING passe PENDING sans que ses prérequis soient évalués ; il part dès qu'une place
     * (et ses ressources ou son agent) est disponible. Sa production démarre avec lui : la barrière des liens entre applications
     * ne la retient plus. Refusé (409) pour un autre statut et pour une porte ou une erreur d'application.
     */
    @Transactional
    public Run lancerMaintenant(Long runId, Geste geste) {
        if (redis != null) {
            return redis.lancerMaintenant(runId, geste);
        }
        verrouillerLaChaineDuRun(runId);
        Run run = findRun(runId);
        geste.verifier(run.getStatus(), "Le run " + runId);
        if (run.getJob().getType() == JobType.GATE || run.getJob().getType() == JobType.ERREUR_APPLICATION) {
            throw ConflictException.etatChange("Une porte ou une erreur d'application ne se lance pas : le moteur l'évalue");
        }
        if (run.getStatus() != RunStatus.WAITING) {
            throw ConflictException.etatChange("Lancement impossible : seul un run WAITING se lance sans attendre (run "
                    + runId + " au statut " + run.getStatus() + ")");
        }
        transiter(runId, RunStatus.WAITING, RunStatus.PENDING, null);
        Production production = run.getProduction();
        if (production.getStatus() == ProductionStatus.PENDING) {
            runState.casProduction(production.getId(), ProductionStatus.PENDING, ProductionStatus.RUNNING, clock.now(), null);
            annoncerProduction(production);
        }
        tracer("START_RUN_NOW", "run " + runId, geste, "prérequis ignorés", runId, production.getId());
        log.info("Run {} lancé sans attendre ses prérequis par {}", runId, geste.who());
        runScheduler.advanceAfterCommit();
        return findRun(runId);
    }

    /** Libère un run HELD (retour WAITING). */
    @Transactional
    public Run releaseRun(Long runId, String who) {
        return releaseRun(runId, Geste.de(who));
    }

    @Transactional
    public Run releaseRun(Long runId, Geste geste) {
        if (redis != null) {
            return redis.liberer(runId, geste);
        }
        String who = geste.who();
        Run run = findRun(runId);
        geste.verifier(run.getStatus(), "Le run " + runId);
        if (run.getStatus() != RunStatus.HELD) {
            throw new RequeteInvalide("Seuls les runs HELD peuvent être libérés (statut actuel : " + run.getStatus() + ")");
        }
        transiter(runId, RunStatus.HELD, RunStatus.WAITING, null);
        tracer("RELEASE_RUN", "run " + runId, geste, null, runId, run.getProduction().getId()); // événement temps réel : voir le CAS (aspect)
        runScheduler.advanceAfterCommit();
        return findRun(runId);
    }

    /** Arrêt : interrompt réellement l'exécution en cours et clos le run ABORTED. */
    @Transactional
    public Run abortRun(Long runId, String who) {
        return abortRun(runId, Geste.de(who));
    }

    @Transactional
    public Run abortRun(Long runId, Geste geste) {
        if (redis != null) {
            return redis.arreter(runId, geste);
        }
        String who = geste.who();
        Run run = findRun(runId);
        geste.verifier(run.getStatus(), "Le run " + runId);
        RunExecutor executor = executors.get(run.getJob().getType());
        boolean killed = executor != null && executor.abort(run);
        if (!abandonner(run, killed, executor, geste.strict())) {
            throw geste.strict() ? ConflictException.etatChange("Le run " + runId + " a changé d'état entre-temps")
                    : new ConflictException("Arrêt impossible : le run " + runId + " s'est terminé entre-temps");
        }
        metrics.runAborted();
        tracer("ABORT_RUN", "run " + runId, geste, killed ? "process interrompu réellement" : null, runId,
                run.getProduction().getId());
        log.info("Run {} ABORTED par {} (killed={})", runId, who, killed);
        runScheduler.advanceAfterCommit();
        return findRun(runId);
    }

    /** Relance l'intégralité d'une production (tous les runs repartent de zéro). */
    @Transactional
    public Production rerunProduction(Long productionId, String who) {
        if (redis != null) {
            return redis.relancer(productionId, who);
        }
        verrouillerLaChaine(productionId);
        refuserSiRunAgentEnCours(productionId, r -> true);
        Production production = findProduction(productionId);
        for (Run run : runRepository.findByProductionId(productionId)) {
            run.setStatus(RunStatus.WAITING);
            run.setAttempt(0);
            run.setExitCode(null);
            run.setEndedAt(null);
            run.setOutputRef(null);
            run.setNextAttemptAt(null);
            runRepository.save(run);
        }
        runRepository.effacerSautsOperateur(productionId);
        runRepository.effacerRetardsEtFins(productionId);
        // les étapes ajoutées à la chaîne depuis la création de la production
        // n'ont pas de run : on les crée
        Set<Long> stepsWithRun = runRepository.findByProductionId(productionId).stream()
                .filter(r -> r.getChainStep() != null)
                .map(r -> r.getChainStep().getId())
                .collect(Collectors.toSet());
        for (ChainStep step : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(production.getChain().getId())) {
            if (!stepsWithRun.contains(step.getId())) {
                Run run = new Run();
                run.setProduction(production);
                run.setChainStep(step);
                run.setJob(step.getJob());
                run.setStatus(RunStatus.WAITING);
                run.setAttempt(0);
                run.setScheduledAt(Instant.now());
                runRepository.save(run);
                log.info("Run créé pour la nouvelle étape {} (production {})", step.getName(), productionId);
            }
        }
        production.setStatus(ProductionStatus.PENDING);
        production.setStartedAt(null);
        production.setEndedAt(null);
        productionRepository.save(production);
        tracer("RERUN_PRODUCTION", "production " + productionId, Geste.de(who), null, null, productionId);
        annoncerProduction(production);
        log.info("Relance complète de la production {}", productionId);
        runScheduler.advanceAfterCommit();
        return production;
    }

    /**
     * Reprise à partir des runs en échec, réservée aux productions closes DONE_KO ou ABORTED :
     * les runs DONE_KO / ABORTED et les SKIPPED repassent en WAITING (compteurs remis à zéro), les
     * DONE_OK et les runs HELD sont conservés, la production repasse RUNNING (même date de production).
     * Une production encore PENDING / RUNNING est refusée : la reprise entrerait en course avec sa
     * clôture par le moteur (reconcile RUNNING -> DONE_KO), qui laisserait des runs WAITING orphelins. Le moteur réévalue ensuite les
     * dépendances : un SKIPPED dû à une condition non remplie (ex. ON_FAILURE) est de nouveau sauté.
     *
     * <p>La ligne de production est verrouillée (FOR UPDATE) le temps de la transaction : deux
     * reprises simultanées sont sérialisées, la seconde relit les runs déjà remis en WAITING et
     * reçoit un 409. Les runs sont modifiés dans cette transaction ; l'avancement (CAS REQUIRES_NEW)
     * n'est lancé qu'après commit.
     *
     * @throws ConflictException si un run de la production est RUNNING, si la production n'est pas
     *         DONE_KO / ABORTED, ou si aucun run n'a échoué
     */
    @Transactional
    public Production resumeProduction(Long productionId, String who) {
        return resumeProduction(productionId, Geste.de(who));
    }

    @Transactional
    public Production resumeProduction(Long productionId, Geste geste) {
        if (redis != null) {
            return redis.reprendre(productionId, geste);
        }
        String who = geste.who();
        verrouillerLaChaine(productionId);
        Production production = productionRepository.findByIdForUpdate(productionId)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
        geste.verifier(production.getStatus(), "La production " + productionId);
        List<Run> runs = runRepository.findByProductionId(productionId);
        if (runs.stream().anyMatch(r -> r.getStatus() == RunStatus.RUNNING)) {
            throw new ConflictException("Reprise impossible : un run de la production " + productionId
                    + " est en cours d'exécution");
        }
        if (production.getStatus() == ProductionStatus.PENDING || production.getStatus() == ProductionStatus.RUNNING) {
            throw new ConflictException("Reprise impossible : la production " + productionId + " est encore "
                    + production.getStatus() + " ; attendre la fin de la production avant de la reprendre");
        }
        if (production.getStatus() != ProductionStatus.DONE_KO && production.getStatus() != ProductionStatus.ABORTED) {
            throw new ConflictException("Reprise impossible : seule une production DONE_KO ou ABORTED peut être"
                    + " reprise (production " + productionId + " au statut " + production.getStatus() + ")");
        }
        long enEchec = runs.stream()
                .filter(r -> r.getStatus() == RunStatus.DONE_KO || r.getStatus() == RunStatus.ABORTED)
                .count();
        if (enEchec == 0 && !production.isEnErreur()) {
            throw new ConflictException("Reprise impossible : aucun run en échec dans la production "
                    + productionId + " (statut " + production.getStatus() + ")");
        }
        production.setStatus(ProductionStatus.RUNNING);
        production.setEndedAt(null);
        if (production.getStartedAt() == null) {
            production.setStartedAt(clock.now());
        }
        // la requête ciblée flushe d'abord la production modifiée
        int repris = runRepository.resetForResume(productionId,
                List.of(RunStatus.DONE_KO, RunStatus.ABORTED, RunStatus.SKIPPED), RunStatus.WAITING);
        if (production.isEnErreur()) {
            // mise en erreur par un job ERREUR_APPLICATION : drapeau effacé, ses runs réévalués (ils la remettront si besoin)
            runRepository.resetErreursApplicationForResume(productionId, RunStatus.WAITING);
            productionRepository.effacerErreur(productionId);
        }
        tracer("RESUME_PRODUCTION", "production " + productionId, geste,
                repris + " run(s) repris dont " + enEchec + " en échec", null, productionId);
        annoncerProduction(production);
        log.info("Reprise de la production {} par {} : {} run(s) remis en WAITING", productionId, who, repris);
        runScheduler.advanceAfterCommit();
        return productionRepository.findById(productionId).orElseThrow();
    }

    /**
     * Force OK un run en échec (DONE_KO ou ABORTED) : il compte désormais comme DONE_OK pour
     * l'évaluation des dépendances aval, y compris les conditions ON_FAILURE (qui ne seront donc pas jouées).
     * Les runs SKIPPED de la production repassent WAITING (production close rouverte en RUNNING).
     * Les transitions passent par le CAS (REQUIRES_NEW) : aucune modification n'est laissée en attente
     * dans la transaction englobante, le détail est complété par une requête ciblée après le CAS.
     *
     * @throws ConflictException si le run n'est ni DONE_KO ni ABORTED (ou a changé d'état entre-temps)
     */
    @Transactional
    public Run forceOk(Long runId, String who) {
        return forceOk(runId, Geste.de(who));
    }

    @Transactional
    public Run forceOk(Long runId, Geste geste) {
        if (redis != null) {
            return redis.forcerOk(runId, geste);
        }
        String who = geste.who();
        verrouillerLaChaineDuRun(runId);
        Long productionId = findRun(runId).getProduction().getId();
        // verrou de ligne sur la production avant les CAS : sérialise avec une reprise ou un autre forçage
        Production production = productionRepository.findByIdForUpdate(productionId)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
        Run run = findRun(runId);
        RunStatus avant = run.getStatus();
        geste.verifier(avant, "Le run " + runId);
        if (avant != RunStatus.DONE_KO && avant != RunStatus.ABORTED) {
            throw new ConflictException("Forçage impossible : seul un run DONE_KO ou ABORTED peut être forcé OK"
                    + " (run " + runId + " au statut " + avant + ")");
        }
        // deux tentatives : le statut a pu passer de DONE_KO à ABORTED (ou l'inverse) entre la lecture et le CAS
        boolean force = runState.casRun(runId, avant, RunStatus.DONE_OK)
                || !geste.strict() && runState.casRun(runId, avant == RunStatus.DONE_KO ? RunStatus.ABORTED : RunStatus.DONE_KO,
                        RunStatus.DONE_OK);
        if (!force) {
            throw ConflictException.etatChange("Forçage impossible : le run " + runId + " a changé d'état entre-temps");
        }
        runRepository.setEndedAtIfNull(runId, clock.now());
        runRepository.markForced(runId);
        boolean rouverte = production.getStatus() == ProductionStatus.DONE_KO
                || production.getStatus() == ProductionStatus.ABORTED;
        if (rouverte) {
            // production close : on la rouvre ; les autres runs en échec ne sont pas touchés
            production.setStatus(ProductionStatus.RUNNING);
            production.setEndedAt(null);
            productionRepository.save(production);
            annoncerProduction(production);
        }
        // quel que soit le statut de la production (un aval a pu être sauté alors qu'une autre branche
        // tourne encore), les runs sautés repartent en WAITING : le moteur réévalue les dépendances et
        // saute de nouveau ceux qui ne peuvent toujours pas être joués. La fin de production étant
        // conditionnée à l'absence de run non terminé, elle ne peut pas se conclure sur une lecture
        // antérieure à cette remise en WAITING.
        runRepository.resetSkippedForResume(production.getId(), RunStatus.SKIPPED, RunStatus.WAITING);
        Run fresh = findRun(runId);
        String trace = "forcé par " + who + " le " + clock.now();
        runRepository.updateDetails(runId,
                (fresh.getDetails() == null || fresh.getDetails().isBlank() ? "" : fresh.getDetails() + " | ") + trace);
        tracer("FORCE_OK_RUN", "run " + runId, geste, "statut précédent : " + avant, runId, productionId);
        log.info("Run {} forcé OK par {} (précédemment {})", runId, who, avant);
        runScheduler.advanceAfterCommit();
        return findRun(runId);
    }

    /**
     * « Modifier le statut » : écriture directe du statut d'un run (DONE_OK, DONE_KO, RUNNING ou WAITING), quel que
     * soit son statut actuel (même statut : sans effet). Le moteur n'est pas consulté : RUNNING ne lance rien, WAITING
     * remet le run comme neuf (il attendra ses dépendances), DONE_* clôt le run. Si une exécution réelle tournait et
     * que le nouveau statut n'est pas RUNNING, son arrêt est d'abord tenté comme pour « Arrêter ». La production est
     * rouverte (RUNNING) quand elle était terminée, ou PENDING avec RUNNING visé ; l'avancement part après commit.
     *
     * @throws IllegalArgumentException si le statut visé n'est pas DONE_OK, DONE_KO, RUNNING ou WAITING
     */
    @Transactional
    public Run definirStatut(Long runId, RunStatus cible, String who) {
        if (cible != RunStatus.DONE_OK && cible != RunStatus.DONE_KO && cible != RunStatus.RUNNING
                && cible != RunStatus.WAITING) {
            throw new RequeteInvalide("Statut non modifiable : " + cible
                    + " (valeurs permises : DONE_OK, DONE_KO, RUNNING, WAITING)");
        }
        if (redis != null) {
            return redis.definirStatut(runId, cible, who);
        }
        verrouillerLaChaineDuRun(runId);
        Long productionId = findRun(runId).getProduction().getId();
        Production production = productionRepository.findByIdForUpdate(productionId)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
        Run run = findRun(runId);
        RunStatus avant = run.getStatus();
        if (avant == cible) {
            return run;
        }
        if (cible != RunStatus.RUNNING && (avant == RunStatus.RUNNING || avant == RunStatus.PENDING)) {
            RunExecutor executor = executors.get(run.getJob().getType());
            if (executor != null && avant == RunStatus.RUNNING) {
                executor.abort(run); // arrêt réel tenté, le statut choisi n'est pas modifié par l'arrêt
            }
            runState.libererJetonsDuRun(runId);
            run = findRun(runId);
            avant = run.getStatus();
            if (avant == cible) {
                return run;
            }
        }
        Instant maintenant = clock.now();
        String trace = "Statut forcé à " + cible + " par " + who;
        String details = trace + (run.getDetails() == null || run.getDetails().isBlank() ? "" : " | " + run.getDetails());
        int lignes = switch (cible) {
            case DONE_OK -> runRepository.forcerTerminal(runId, avant, cible, maintenant, 0, details);
            case DONE_KO -> runRepository.forcerTerminal(runId, avant, cible, maintenant, 1, details);
            case RUNNING -> runRepository.forcerEnCours(runId, avant, maintenant, details);
            default -> runRepository.forcerEnAttente(runId, avant, details);
        };
        if (lignes != 1) {
            throw new ConflictException("Le run " + runId + " a changé d'état entre-temps (attendu : " + avant
                    + ") ; relire son état et recommencer");
        }
        if (cible == RunStatus.DONE_OK || cible == RunStatus.WAITING) {
            // les avals sautés sont réévalués par le moteur (comme « forcer OK » et la reprise)
            runRepository.resetSkippedForResume(productionId, RunStatus.SKIPPED, RunStatus.WAITING);
        }
        ProductionStatus ps = production.getStatus();
        boolean terminee = ps == ProductionStatus.DONE_OK || ps == ProductionStatus.DONE_KO
                || ps == ProductionStatus.ABORTED || ps == ProductionStatus.SKIPPED;
        boolean rouvrir = (cible == RunStatus.RUNNING && (terminee || ps == ProductionStatus.PENDING))
                || (cible == RunStatus.WAITING && terminee)
                || (cible == RunStatus.DONE_OK && (ps == ProductionStatus.DONE_KO || ps == ProductionStatus.ABORTED));
        if (rouvrir) {
            production.setStatus(ProductionStatus.RUNNING);
            production.setEndedAt(null);
            if (production.getStartedAt() == null) {
                production.setStartedAt(maintenant);
            }
            productionRepository.save(production);
        }
        tracer("RUN_STATUS_SET", "run " + runId, Geste.de(who), avant + " → " + cible, runId, productionId);
        Run apres = findRun(runId);
        annoncerRun(production, apres);
        annoncerProduction(production);
        log.info("Statut du run {} forcé de {} à {} par {}", runId, avant, cible, who);
        runScheduler.advanceAfterCommit();
        return apres;
    }

    /** Arrête tous les runs actifs de la production et clos cette dernière. */
    @Transactional
    public Production abortProduction(Long productionId, String who) {
        if (redis != null) {
            return redis.arreterProduction(productionId, who);
        }
        Production production = findProduction(productionId);
        for (Run run : runRepository.findByProductionId(productionId)) {
            if (run.getStatus() == RunStatus.RUNNING || run.getStatus() == RunStatus.PENDING
                    || run.getStatus() == RunStatus.WAITING || run.getStatus() == RunStatus.HELD) {
                RunExecutor executor = executors.get(run.getJob().getType());
                boolean killed = executor != null && executor.abort(run);
                if (abandonner(run, killed, executor, false)) {
                    metrics.runAborted();
                } // sinon : terminé entre-temps, rien à arrêter (son résultat est conservé)
            }
        }
        production.setStatus(ProductionStatus.ABORTED);
        production.setEndedAt(Instant.now());
        productionRepository.save(production);
        tracer("ABORT_PRODUCTION", "production " + productionId, Geste.de(who), null, null, productionId);
        annoncerProduction(production);
        log.info("Production {} ABORTED par {}", productionId, who);
        runScheduler.advanceAfterCommit();
        return production;
    }

    /**
     * Transition d'un run par CAS SQL dans la transaction courante, sur le statut lu : le verrou de ligne
     * est tenu jusqu'au commit, et une transition du moteur survenue depuis la lecture (CAS en REQUIRES_NEW)
     * n'est jamais écrasée. Réécrire l'entité lue (save) la remplacerait par son statut périmé.
     *
     * @throws ConflictException si le run n'est plus dans le statut {@code attendu}
     */
    private void transiter(Long runId, RunStatus attendu, RunStatus cible, Instant fin) {
        if (runRepository.cas(runId, attendu, cible, null, fin) != 1) {
            throw ConflictException.etatChange("Le run " + runId + " a changé d'état entre-temps (attendu : " + attendu
                    + ") ; relire son état et recommencer");
        }
    }

    /**
     * Clôt le run en ABORTED par CAS sur son statut (relu et retenté si le moteur l'a fait avancer entre-temps,
     * par exemple WAITING -> PENDING) ; le détail est complété par une requête ciblée.
     *
     * <p>Si le CAS n'aboutit qu'au réessai, depuis un statut différent de celui vu par l'arrêt (remise à un agent
     * commitée entre la lecture et le CAS : PENDING lu, RUNNING réel), l'arrêt déjà tenté sur le run périmé n'a rien
     * transmis : il est refait sur le run frais, pour que l'{@code ARRETER} parte (après commit) et que le script
     * ne reste pas en cours d'exécution.
     *
     * @param strict un seul essai, sur le statut lu (statut attendu par l'opérateur)
     * @return faux si le run est devenu terminal entre-temps : il n'y a plus rien à arrêter et son résultat
     *         n'est pas écrasé
     */
    private boolean abandonner(Run lu, boolean processTue, RunExecutor executor, boolean strict) {
        Long runId = lu.getId();
        RunStatus statut = lu.getStatus();
        String details = (lu.getDetails() == null ? "" : lu.getDetails() + " | ")
                + "ABORTED par opérateur" + (processTue ? " (process tué)" : "");
        Run frais = null;
        // strict : statut attendu par l'opérateur, pas de nouvel essai sur un statut qui a bougé
        for (int essai = 0; essai < (strict ? 1 : 3); essai++) {
            if (runRepository.cas(runId, statut, RunStatus.ABORTED, null, Instant.now()) == 1) {
                runRepository.updateDetails(runId, details);
                if (frais != null && executor != null && statut == RunStatus.RUNNING) {
                    executor.abort(frais); // arrêt refait sur le statut frais (ARRETER après commit)
                }
                return true;
            }
            frais = findRun(runId);
            RunStatus courant = frais.getStatus();
            if (courant == RunStatus.DONE_OK || courant == RunStatus.DONE_KO || courant == RunStatus.ABORTED
                    || courant == RunStatus.SKIPPED) {
                return false;
            }
            statut = courant;
        }
        return false;
    }

    /** Annonce (après commit) le statut d'un run modifié sans CAS ; contexte connu, aucune lecture à faire. */
    private void annoncerRun(Production production, Run run) {
        temps.publier(EvenementTempsReel.run(production.getChain().getId(), production.getId(), run.getId(),
                run.getStatus().name(), production.getChain().getEnvironmentCode()));
    }

    /** Annonce (après commit) le statut d'une production modifiée sans CAS ; le client relit ses runs. */
    private void annoncerProduction(Production production) {
        temps.publier(EvenementTempsReel.production(production.getChain().getId(), production.getId(),
                production.getStatus().name(), production.getChain().getEnvironmentCode()));
    }

    /** Redémarre l'ordre quand une production relancée passe au statut RUNNING. */
    /** Audit d'un geste d'exploitation : run, production et motif dans leurs colonnes (journal, #266). */
    private void tracer(String action, String cible, Geste geste, String details, Long runId, Long productionId) {
        audit.record(action, cible, geste.who(), details, null,
                AuditService.Exploitation.geste(runId, productionId, geste.motif()));
    }

    private void wakeProduction(Production production, String who, String action, String detail,
                                AuditService.Exploitation exploitation) {
        if (production.getStatus() == ProductionStatus.DONE_OK || production.getStatus() == ProductionStatus.DONE_KO
                || production.getStatus() == ProductionStatus.ABORTED) {
            production.setStatus(ProductionStatus.RUNNING);
            production.setEndedAt(null);
            productionRepository.save(production);
            annoncerProduction(production);
        }
        audit.record(action, "production " + production.getId(), who, detail, null, exploitation);
    }

    /**
     * Verrou de ligne sur la chaîne de la production, pris en premier par les actions qui remettent une
     * production en route : elles attendent la fin d'une publication en cours (même ligne verrouillée par
     * son CAS de version) au lieu de relancer sur l'ancienne conception pendant qu'elle se valide.
     * Ordre constant chaîne puis production : pas d'interblocage avec les autres verrous. La chaîne est lue
     * en projection scalaire pour ne charger aucune entité avant le verrou.
     */
    private void verrouillerLaChaine(Long productionId) {
        productionRepository.findChainIdById(productionId).ifPresent(chainRepository::lockById);
    }

    /**
     * Refuse (409) une relance tant qu'un run {@code AGENT} concerné tourne encore sur un agent : la relancer
     * donnerait deux exécutions du même script. Lignes verrouillées dans l'ordre chaîne (déjà prise) puis agents
     * (identifiants croissants) puis runs : une remise concurrente ({@code remettreAgent}, verrou agent) est sérialisée
     * avec la relance, et l'état des runs est relu en base après les verrous.
     */
    private void refuserSiRunAgentEnCours(Long productionId, java.util.function.Predicate<Run> concerne) {
        List<Run> candidats = runRepository.findByProductionId(productionId).stream()
                .filter(r -> r.getJob() != null && r.getJob().getType() == JobType.AGENT)
                .filter(concerne)
                .toList();
        java.util.TreeSet<Long> agentIds = new java.util.TreeSet<>();
        for (Run r : candidats) {
            Job job = r.getJob();
            if (r.getAgentId() != null) {
                agentIds.add(r.getAgentId());
            }
            if (job.getAgentId() != null) {
                agentIds.add(job.getAgentId());
            }
        }
        agentIds.forEach(agentRepository::lockById);
        for (Run r : candidats) {
            if (runRepository.statutDe(r.getId()) == RunStatus.RUNNING) {
                Long agentId = r.getAgentId() != null ? r.getAgentId() : r.getJob().getAgentId();
                String nom = agentId == null ? "?"
                        : agentRepository.findById(agentId).map(a -> a.getNom()).orElse("?");
                throw new ConflictException("Relance impossible : un script tourne encore sur l'agent " + nom
                        + " (run " + r.getId() + "), arrêtez d'abord le run");
            }
        }
    }

    private void verrouillerLaChaineDuRun(Long runId) {
        runRepository.findProductionIdById(runId).ifPresent(this::verrouillerLaChaine);
    }

    private Run findRun(Long runId) {
        return runRepository.findById(runId)
                .orElseThrow(() -> new ResourceNotFoundException("Run introuvable : " + runId));
    }

    private Production findProduction(Long productionId) {
        return productionRepository.findById(productionId)
                .orElseThrow(() -> new ResourceNotFoundException("Production introuvable : " + productionId));
    }
}
