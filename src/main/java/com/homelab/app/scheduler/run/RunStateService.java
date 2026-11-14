package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.AlertService;
import com.homelab.app.scheduler.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Transitions d'état d'un run et d'une production — toutes passent par compare-and-swap SQL
 * dans une transaction dédiée (REQUIRES_NEW) afin d'être immédiatement commitées avant
 * tout lancement de thread asynchrone d'exécuteur.
 */
@Service
public class RunStateService {

    private static final Logger log = LoggerFactory.getLogger(RunStateService.class);

    private final RunRepository runRepository;
    private final ProductionRepository productionRepository;
    private final SchedulerMetrics metrics;
    private final AlertService alerts;
    private final ClockService clock;
    /** Publie {@link com.homelab.app.scheduler.AvancementDemande} (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher evenements;
    /** Verrou de ligne de l'agent pour la remise (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentRepository agentRepository;

    public RunStateService(RunRepository runRepository, ProductionRepository productionRepository,
                           SchedulerMetrics metrics, AlertService alerts, ClockService clock) {
        this.runRepository = runRepository;
        this.productionRepository = productionRepository;
        this.metrics = metrics;
        this.alerts = alerts;
        this.clock = clock;
    }

    /**
     * PENDING -> RUNNING (CAS). Commité immédiatement avant le lancement du worker.
     * {@code startedAt} = début de la tentative en cours (remplacé à chaque tentative) : le seuil
     * d'orphelin, le dépassement de durée et la durée prévue portent sur la tentative, sans les
     * tentatives précédentes ni les délais de relance.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRunning(Run run) {
        Instant now = clock.now();
        int rows = runRepository.cas(run.getId(), RunStatus.PENDING, RunStatus.RUNNING, now, null);
        if (rows == 1) {
            Optional<Run> fresh = runRepository.findById(run.getId());
            fresh.ifPresent(r -> {
                r.setStartedAt(now);
                r.setAttempt((r.getAttempt() == null ? 0 : r.getAttempt()) + 1);
                r.setNextAttemptAt(null);
                runRepository.saveAndFlush(r);
            });
            metrics.runDispatched();
            return true;
        }
        return false;
    }

    /**
     * Remise d'un run {@code AGENT} à son agent : CAS {@code PENDING -> RUNNING} qui pose aussi {@code lancement_id},
     * {@code agent_id} (agent figé sur le run), {@code remis_le}, {@code started_at}, {@code attempt + 1},
     * {@code next_attempt_at = NULL} et efface le {@code recu_le} d'une tentative précédente. Commité avant l'envoi du
     * {@code LANCER} : c'est le SEUL passage avant l'envoi (CAS perdu ⇒ rien n'est envoyé).
     *
     * <p>La ligne de l'agent est d'abord verrouillée ({@code SELECT … FOR UPDATE}) : les remises d'un même agent sont
     * sérialisées entre fils et entre répliques, et la suspension et la limite {@code runs_max} sont relues en base
     * sous ce verrou. Garantie : une remise n'aboutit jamais vers un agent suspendu (suspension commitée avant elle),
     * et le nombre de runs {@code RUNNING} figés sur l'agent ne dépasse jamais {@code runs_max} (sauf baisse de
     * {@code runs_max} par l'opérateur alors que des runs tournent : aucun n'est retiré, les remises attendent).
     *
     * @return vrai si ce run vient d'être remis sous ce {@code lancementId} ; faux si le run n'est plus {@code PENDING},
     *     si son retry n'est pas échu, si son job ne vise plus cet agent, ou si l'agent est absent, suspendu ou plein
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean remettreAgent(Long runId, Long agentId, String lancementId) {
        Optional<Agent> verrou = agentRepository.lockById(agentId);
        if (verrou.isEmpty()) {
            return false;
        }
        Agent agent = verrou.get();
        if (agent.isSuspendu() || runRepository.compterRunningDeLAgent(agentId) >= agent.getRunsMax()) {
            return false;
        }
        if (runRepository.remettreAgent(runId, agent, lancementId, clock.now()) != 1) {
            return false;
        }
        metrics.runDispatched();
        return true;
    }

    /**
     * Échec d'un run {@code AGENT} avant toute remise (payload illisible) : CAS {@code PENDING -> DONE_KO} avec ce
     * détail. Conditionné à {@code PENDING} : un run remis entre-temps (autre fil, autre réplique) n'est jamais touché.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean echecAvantRemise(Long runId, String details) {
        if (runRepository.cas(runId, RunStatus.PENDING, RunStatus.DONE_KO, null, clock.now()) != 1) {
            return false;
        }
        Run saved = runRepository.findById(runId).orElseThrow();
        saved.setDetails(truncate(details, 32 * 1024));
        runRepository.saveAndFlush(saved);
        log.info("Run {} (production {}) -> DONE_KO avant remise", runId, saved.getProduction().getId());
        demanderAvancement(runId);
        metrics.runTermine(saved.getJob().getType().name(), RunStatus.DONE_KO.name());
        alerts.runFailed(saved);
        return true;
    }

    /**
     * Réserve le renvoi du {@code LANCER} d'un run resté sans {@code RECU} (même {@code lancementId}) : avance
     * {@code remis_le} si le run est encore {@code RUNNING} sous ce lancement, sans accusé, et remis avant
     * {@code avant}. Vrai pour un seul appelant par fenêtre de renvoi (fils et répliques confondus).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean marquerRenvoi(Long runId, String lancementId, Instant avant) {
        return runRepository.marquerRenvoi(runId, lancementId, avant, clock.now()) == 1;
    }

    /**
     * Accusé de réception d'un lancement par l'agent ({@code RECU}, ou lancement cité dans les {@code enCours} de son
     * {@code BONJOUR}) : {@code recu_le = maintenant} par un UPDATE ciblé sur le {@code lancementId}, seulement si le run
     * est figé sur cet agent et n'a pas encore d'accusé. Vrai si l'accusé a été posé.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean marquerRecu(Long agentId, String lancementId) {
        return runRepository.marquerRecu(lancementId, agentRepository.getReferenceById(agentId), clock.now()) == 1;
    }

    /**
     * Référence de sortie d'un run encore RUNNING (ex. Job k8s créé), par un UPDATE ciblé conditionné au
     * statut : aucune autre colonne n'est touchée, et une transition survenue depuis le CAS PENDING ->
     * RUNNING (abort, autre instance) n'est pas écrasée. Renvoie faux si le run n'est plus RUNNING.
     * REQUIRES_NEW comme les autres écritures du moteur (appelable depuis un rappel afterCommit).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean referencerSiRunning(Long runId, String outputRef) {
        return runRepository.updateOutputRefIfRunning(runId, truncate(outputRef, 32768)) == 1;
    }

    /** * -> DONE_OK / DONE_KO (CAS avec l'état lu avant l'appel). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markTerminal(Run run, RunStatus finalStatus, Integer exitCode, String outputRef, String details) {
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        if (fresh.getStatus() == RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, résultat exécuteur ignoré", run.getId());
            return;
        }
        Instant now = clock.now();
        int rows = runRepository.cas(run.getId(), fresh.getStatus(), finalStatus, fresh.getStartedAt(), now);
        if (rows != 1) {
            log.warn("Run {} : transition {} -> {} perdue (état modifié entre-temps)", run.getId(), fresh.getStatus(), finalStatus);
            return;
        }
        Run saved = runRepository.findById(run.getId()).orElseThrow();
        saved.setExitCode(exitCode);
        if (outputRef != null) {
            saved.setOutputRef(truncate(outputRef, 32768));
        }
        if (details != null) {
            saved.setDetails(truncate(details, 32 * 1024));
        }
        runRepository.saveAndFlush(saved);
        log.info("Run {} (production {}) -> {}", run.getId(), saved.getProduction().getId(), finalStatus);
        demanderAvancement(run.getId());
        metrics.runTermine(saved.getJob().getType().name(), finalStatus.name());
        if (finalStatus == RunStatus.DONE_KO) {
            // aiguillage et envoi après le commit, hors de cette transaction ; ne lève jamais d'exception
            alerts.runFailed(saved);
        }
    }

    /**
     * Échec d'exécution (appelé depuis le thread de l'exécuteur).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handleFailure(Run run, Integer exitCode, String details) {
        if (run == null || run.getId() == null) {
            return;
        }
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        if (fresh.getStatus() == RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, retry annulé", run.getId());
            return;
        }
        Job job = fresh.getJob();
        int retries = job.getRetryCount() != null ? job.getRetryCount() : 0;
        int attempt = fresh.getAttempt() != null ? fresh.getAttempt() : 0;
        if (attempt < 1 + retries) {
            long delayMs = (job.getRetryDelaySeconds() != null
                    ? job.getRetryDelaySeconds() : 60) * 1000L;
            int rows = runRepository.cas(run.getId(), fresh.getStatus(), RunStatus.PENDING,
                    fresh.getStartedAt(), null);
            if (rows == 1) {
                Run saved = runRepository.findById(run.getId()).orElseThrow();
                saved.setNextAttemptAt(clock.now().plusMillis(delayMs));
                saved.setExitCode(exitCode);
                if (details != null) {
                    saved.setDetails(truncate(details, 32 * 1024));
                }
                runRepository.saveAndFlush(saved);
                log.warn("Run {} en échec, tentative suivante dans {} s ({}/{})",
                        run.getId(), delayMs / 1000, attempt, 1 + retries);
                return;
            }
        }
        markTerminal(fresh, RunStatus.DONE_KO, exitCode, fresh.getOutputRef(), details);
    }

    /** Transition CAS générique sur un run (WAITING->PENDING, WAITING->SKIPPED, etc.). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean casRun(Long runId, RunStatus expected, RunStatus target) {
        Instant endedAt = (target == RunStatus.SKIPPED || target == RunStatus.ABORTED) ? clock.now() : null;
        int rows = runRepository.cas(runId, expected, target, null, endedAt);
        if (rows == 1 && (target == RunStatus.SKIPPED || target == RunStatus.ABORTED || target == RunStatus.DONE_OK
                || target == RunStatus.DONE_KO)) {
            demanderAvancement(runId);
        }
        return rows == 1;
    }

    /** Annonce qu'un run a changé d'état ; livrée après le commit de cette transaction, ne lève jamais d'exception. */
    private void demanderAvancement(Long runId) {
        if (evenements != null) {
            try {
                evenements.publishEvent(new com.homelab.app.scheduler.AvancementDemande(runId));
            } catch (RuntimeException e) {
                log.warn("Publication de la demande d'avancement impossible (le tick prendra le relais)", e);
            }
        }
    }

    /** Statuts d'un run non terminé : leur présence interdit la fin de la production. */
    static final List<RunStatus> RUNS_ACTIFS =
            List.of(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.HELD);

    /**
     * Transition CAS sur une production (PENDING->RUNNING, RUNNING->DONE_OK/DONE_KO).
     * <p>
     * Vers un statut terminal, le CAS n'aboutit que si aucun run de la production n'est encore
     * WAITING / PENDING / RUNNING / HELD ({@link ProductionRepository#casTerminal}). La ligne de
     * production est d'abord verrouillée (FOR UPDATE, le même verrou que la reprise et le forçage) :
     * l'UPDATE conditionnel est ensuite une nouvelle instruction, dont l'instantané (READ COMMITTED)
     * voit les runs remis en WAITING par une action opérateur commitée pendant l'attente du verrou.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int casProduction(Long prodId, ProductionStatus expected, ProductionStatus target,
                             Instant startedAt, Instant endedAt) {
        if (target == ProductionStatus.DONE_OK || target == ProductionStatus.DONE_KO
                || target == ProductionStatus.ABORTED) {
            if (productionRepository.findByIdForUpdate(prodId).isEmpty()) {
                return 0;
            }
            return productionRepository.casTerminal(prodId, expected, target, startedAt, endedAt, RUNS_ACTIFS);
        }
        return productionRepository.cas(prodId, expected, target, startedAt, endedAt);
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }
}
