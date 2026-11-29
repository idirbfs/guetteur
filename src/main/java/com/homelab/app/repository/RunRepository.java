package com.homelab.app.repository;

import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RunRepository extends JpaRepository<Run, Long> {

    List<Run> findByProductionId(Long productionId);

    /** Productions de ces runs (avancement ciblé, #148) : {@code [runId, productionId]}. */
    @Query("select r.id, r.production.id from Run r where r.id in :ids")
    List<Object[]> productionsDesRuns(@Param("ids") java.util.Collection<Long> ids);

    /** Job et nombre de tentatives de plusieurs runs en une requête (CAS par lot : plus de findById par run). */
    @Query("select new com.homelab.app.scheduler.run.AvantDemarrage(r.id, r.job.id, r.attempt) from Run r where r.id in :ids")
    List<com.homelab.app.scheduler.run.AvantDemarrage> avantDemarrage(@Param("ids") java.util.Collection<Long> ids);

    /** Runs avec tout ce que la mesure de SLA lit (production, chaîne, environnement, étape, job), en une requête. */
    @Query("select r from Run r join fetch r.production p join fetch p.chain c"
            + " left join fetch r.chainStep join fetch r.job j where r.id in :ids")
    List<Run> pourMesureSla(@Param("ids") java.util.Collection<Long> ids);

    /** (production, étape, fin) des runs terminés de ces productions : fins des prédécesseurs pour la mesure de SLA. */
    @Query("select r.production.id, r.chainStep.id, r.endedAt from Run r where r.production.id in :productionIds"
            + " and r.chainStep is not null and r.endedAt is not null")
    List<Object[]> finsParEtape(@Param("productionIds") java.util.Collection<Long> productionIds);

    /** Vrai si le run est RUNNING sous ce lancement (vérification après un lot JDBC sans nombre de lignes). */
    boolean existsByIdAndLancementIdAndStatus(Long id, String lancementId, RunStatus status);

    /**
     * Motif d'attente d'un run PENDING (UPDATE ciblé : la sauvegarde de l'entité ne l'écrit jamais). N'écrit rien si le
     * motif est déjà celui-là, ou si le run n'est plus PENDING.
     */
    @Modifying
    @Query("update Run r set r.motifAttente = :motif where r.id = :id and r.status = com.homelab.app.domain.RunStatus.PENDING"
            + " and (r.motifAttente is null or r.motifAttente <> :motif)")
    int poserMotifAttente(@Param("id") Long id, @Param("motif") String motif);

    /** Efface le motif d'attente (acquisition réussie) ; n'écrit rien s'il est déjà vide. */
    @Modifying
    @Query("update Run r set r.motifAttente = null where r.id = :id and r.motifAttente is not null")
    int effacerMotifAttente(@Param("id") Long id);

    /** Motifs d'attente de tous les runs PENDING qui en ont un. */
    @Query("select r.motifAttente from Run r where r.motifAttente is not null and r.status = com.homelab.app.domain.RunStatus.PENDING")
    List<String> motifsEnAttente();

    /** Runs PENDING dont le motif commence comme {@code motif} (suffixe {@code %} inclus par l'appelant). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain"})
    @Query("select r from Run r where r.status = com.homelab.app.domain.RunStatus.PENDING and r.motifAttente like :motif order by r.id")
    List<Run> enAttenteDeRessource(@Param("motif") String motif);

    /** Nombre de runs PENDING avec un motif d'attente de ressource. */
    @Query("select count(r) from Run r where r.motifAttente is not null and r.status = com.homelab.app.domain.RunStatus.PENDING")
    long compterEnAttenteDeRessource();

    /**
     * Run remis à un agent sous cet identifiant de lancement (unique) : RECU, DEMARRE, FINI et reprise de session le
     * retrouvent par là. Job, production, chaîne et application sont chargés (secrets du run lus hors transaction).
     */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain"})
    Optional<Run> findByLancementId(String lancementId);

    /**
     * Runs à remettre à un agent : PENDING, job de type AGENT rattaché à cet agent, retry échu ou sans délai, production
     * RUNNING, dans l'ordre des identifiants. Job, production, chaîne et application sont chargés (la remise les lit
     * hors transaction pour construire le LANCER et ses variables).
     */
    @Query("select r from Run r where r.status = com.homelab.app.domain.RunStatus.PENDING"
            + " and r.job.type = com.homelab.app.domain.JobType.AGENT and r.job.agent.id = :agentId"
            + " and (r.nextAttemptAt is null or r.nextAttemptAt <= :now)"
            + " and r.production.status = com.homelab.app.domain.ProductionStatus.RUNNING"
            // un job qui consomme des ressources n'est remis qu'une fois ses jetons acquis par le moteur
            + " and (not exists (select 1 from JobRessource jr where jr.jobId = r.job.id)"
            + "      or exists (select 1 from RessourceJeton t where t.runId = r.id))"
            + " order by r.id")
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain",
            "production.chain.environment", "chainStep"})
    List<Run> pendingsPourAgent(@Param("agentId") Long agentId, @Param("now") Instant now);

    /**
     * Conditions d'une étape de TÊTE remettable avant le passage du moteur (remise « à l'heure ») : run {@code WAITING} d'un
     * job AGENT sans priorité ni ressource, sans prédécesseur dans la chaîne ; production {@code PENDING} sans parent
     * (hors sous-chaîne) dont la chaîne n'a aucun lien entrant (pas de barrière entre applications). Le même critère est
     * répété dans le CAS SQL de {@code RunStateService#remettreAgentLot}, qui reste le seul juge.
     */
    String TETE_REMETTABLE = "r.status = com.homelab.app.domain.RunStatus.WAITING"
            + " and r.job.type = com.homelab.app.domain.JobType.AGENT and r.job.agent.id in :agentIds"
            + " and r.nextAttemptAt is null and r.job.priorite = 0"
            + " and r.production.status = com.homelab.app.domain.ProductionStatus.PENDING"
            + " and r.production.parentRunId is null and r.production.scheduledAt is not null"
            + " and not exists (select 1 from ChainLink l where l.toChainId = r.production.chain.id)"
            + " and not exists (select 1 from ChainDependency d where d.step.id = r.chainStep.id)"
            + " and not exists (select 1 from JobRessource jr where jr.jobId = r.job.id)";

    /** Têtes remettables d'un agent dont le créneau est exactement {@code creneau} et échu ({@code creneau <= now}). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain",
            "production.chain.environment", "chainStep"})
    @Query("select r from Run r where " + TETE_REMETTABLE
            + " and r.production.scheduledAt = :creneau and r.production.scheduledAt <= :now order by r.id")
    List<Run> tetesDuesPourAgents(@Param("agentIds") java.util.Collection<Long> agentIds,
                                  @Param("creneau") Instant creneau, @Param("now") Instant now);

    /** Têtes remettables de ces agents dont le créneau est dans {@code ]now ; horizon]} (préparation anticipée). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain",
            "production.chain.environment", "chainStep"})
    @Query("select r from Run r where " + TETE_REMETTABLE
            + " and r.production.scheduledAt > :now and r.production.scheduledAt <= :horizon order by r.id")
    List<Run> tetesAnticipeesPourAgents(@Param("agentIds") java.util.Collection<Long> agentIds,
                                        @Param("now") Instant now, @Param("horizon") Instant horizon);

    /** {@code [runId, agentId]} des runs dont le job est de type AGENT, parmi ceux demandés (remise groupée, #147). */
    @Query("select r.id, r.job.agent.id from Run r where r.id in :runIds and r.job.type = com.homelab.app.domain.JobType.AGENT")
    List<Object[]> agentsDesJobsDesRuns(@Param("runIds") java.util.Collection<Long> runIds);

    /** Nombre de runs RUNNING figés sur cet agent (limite {@code runs_max}). */
    @Query("select count(r) from Run r where r.status = com.homelab.app.domain.RunStatus.RUNNING and r.agent.id = :agentId")
    long compterRunningDeLAgent(@Param("agentId") Long agentId);

    /** Nombre de runs RUNNING figés par agent : {@code [agentId, nombre]}, une seule requête pour la liste des agents. */
    @Query("select r.agent.id, count(r) from Run r where r.status = com.homelab.app.domain.RunStatus.RUNNING"
            + " and r.agent is not null group by r.agent.id")
    List<Object[]> compterRunningParAgent();

    /** Nombre de runs PENDING dont le job vise un agent : {@code [agentId, nombre]}, une seule requête. */
    @Query("select r.job.agent.id, count(r) from Run r where r.status = com.homelab.app.domain.RunStatus.PENDING"
            + " and r.job.type = com.homelab.app.domain.JobType.AGENT and r.job.agent is not null"
            + " group by r.job.agent.id")
    List<Object[]> compterPendingParAgent();

    /** Nombre de runs PENDING dont le job vise cet agent. */
    @Query("select count(r) from Run r where r.status = com.homelab.app.domain.RunStatus.PENDING"
            + " and r.job.type = com.homelab.app.domain.JobType.AGENT and r.job.agent.id = :agentId")
    long compterPendingDeLAgent(@Param("agentId") Long agentId);

    /** Nombre de runs (tous statuts) figés sur cet agent : l'agent ne peut pas être supprimé tant que l'historique le cite. */
    @Query("select count(r) from Run r where r.agent.id = :agentId")
    long compterRunsDeLAgent(@Param("agentId") Long agentId);

    /**
     * Runs actifs d'un agent pour son détail : RUNNING figés sur lui, puis PENDING dont le job le vise (le tri
     * alphabétique décroissant du statut place RUNNING avant PENDING ; puis par identifiant).
     */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain"})
    @Query("select r from Run r where (r.status = com.homelab.app.domain.RunStatus.RUNNING and r.agent.id = :agentId)"
            + " or (r.status = com.homelab.app.domain.RunStatus.PENDING"
            + " and r.job.type = com.homelab.app.domain.JobType.AGENT and r.job.agent.id = :agentId)"
            + " order by r.status desc, r.id")
    List<Run> actifsDeLAgent(@Param("agentId") Long agentId);

    /** Derniers runs terminés (DONE_OK, DONE_KO, ABORTED) exécutés par cet agent, du plus récent au plus ancien. */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "production", "production.chain"})
    @Query("select r from Run r where r.agent.id = :agentId and r.status in :statuts"
            + " order by r.endedAt desc nulls last, r.id desc")
    List<Run> terminesDeLAgent(@Param("agentId") Long agentId, @Param("statuts") List<RunStatus> statuts,
                               Pageable page);

    /** Runs RUNNING remis à l'agent avant {@code avant} et sans RECU : leur LANCER est à renvoyer (même lancementId). */
    @Query("select r from Run r where r.status = com.homelab.app.domain.RunStatus.RUNNING and r.agent.id = :agentId"
            + " and r.recuLe is null and r.remisLe < :avant order by r.id")
    List<Run> remisSansRecu(@Param("agentId") Long agentId, @Param("avant") Instant avant);

    /**
     * Remise à un agent (CAS {@code PENDING -> RUNNING}) : pose le lancement, fige l'agent, horodate la remise, efface
     * l'accusé d'une tentative précédente, démarre la tentative ({@code started_at}, {@code attempt + 1}, plus de
     * prochain essai). N'aboutit (1) que si le run est encore {@code PENDING}, que son retry est échu et que son job
     * vise toujours cet agent ; sinon 0 et rien n'est écrit. À appeler par {@code RunStateService.remettreAgent}.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = com.homelab.app.domain.RunStatus.RUNNING, r.lancementId = :lancementId,"
            + " r.agent = :agent, r.remisLe = :maintenant, r.recuLe = null, r.startedAt = :maintenant,"
            + " r.attempt = coalesce(r.attempt, 0) + 1, r.nextAttemptAt = null"
            + " where r.id = :id and r.status = com.homelab.app.domain.RunStatus.PENDING"
            + " and (r.nextAttemptAt is null or r.nextAttemptAt <= :maintenant)"
            + " and r.job.id in (select j.id from Job j where j.type = com.homelab.app.domain.JobType.AGENT"
            + " and j.agent = :agent)")
    int remettreAgent(@Param("id") Long id, @Param("agent") com.homelab.app.domain.Agent agent,
                      @Param("lancementId") String lancementId, @Param("maintenant") Instant maintenant);

    /**
     * Réserve le renvoi d'un LANCER resté sans RECU (CAS sur {@code remis_le}) : 1 si cet appel a avancé
     * {@code remis_le}, 0 si le run n'est plus RUNNING sous ce lancement, a été reçu, ou a déjà été renvoyé depuis
     * {@code avant} (par un autre fil ou une autre réplique). Seul l'appelant qui obtient 1 renvoie.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.remisLe = :maintenant where r.id = :id and r.lancementId = :lancementId"
            + " and r.status = com.homelab.app.domain.RunStatus.RUNNING and r.recuLe is null and r.remisLe < :avant")
    int marquerRenvoi(@Param("id") Long id, @Param("lancementId") String lancementId, @Param("avant") Instant avant,
                      @Param("maintenant") Instant maintenant);

    /**
     * Résultat d'un agent (CAS {@code RUNNING → cible}) conditionné AU MÊME lancement : un {@code FINI} rejoué, ou
     * celui d'une tentative précédente (le run a été relancé sous un autre {@code lancementId}, ou n'est plus
     * {@code RUNNING}), ne change rien (0). Pose code retour, détails, fin et prochain essai ({@code cible = PENDING}
     * pour une relance, {@code fin} nulle ; terminal, {@code prochain} nul). À appeler par {@code RunStateService}.
     */
    default int terminerAgent(Long id, String lancementId, RunStatus cible, Integer code, String details, Instant fin,
                              Instant prochain) {
        return terminerAgentAvecFin(id, lancementId, cible, code, details, fin, prochain, finEnregistree(cible));
    }

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :cible, r.exitCode = :code, r.details = :details, r.endedAt = :fin,"
            + " r.nextAttemptAt = :prochain, r.finEnregistreeLe = :finEnregistree"
            + " where r.id = :id and r.lancementId = :lancementId and r.status = com.homelab.app.domain.RunStatus.RUNNING")
    int terminerAgentAvecFin(@Param("id") Long id, @Param("lancementId") String lancementId,
                             @Param("cible") RunStatus cible, @Param("code") Integer code,
                             @Param("details") String details, @Param("fin") Instant fin,
                             @Param("prochain") Instant prochain, @Param("finEnregistree") Instant finEnregistree);

    /**
     * {@code DEMARRE} d'un agent : début réel de la tentative et référence du process ({@code pid:<n>}), par un UPDATE
     * ciblé sur un run encore {@code RUNNING} sous ce lancement ; aucun statut touché. Référence nulle : inchangée.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.startedAt = :debut, r.outputRef = coalesce(:ref, r.outputRef)"
            + " where r.lancementId = :lancementId and r.status = com.homelab.app.domain.RunStatus.RUNNING")
    int demarrageAgent(@Param("lancementId") String lancementId, @Param("debut") Instant debut,
                       @Param("ref") String ref);

    /** Accusé RECU d'un lancement figé sur cet agent (le premier seulement) : 1 si posé. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.recuLe = :maintenant where r.lancementId = :lancementId and r.agent = :agent"
            + " and r.recuLe is null")
    int marquerRecu(@Param("lancementId") String lancementId, @Param("agent") com.homelab.app.domain.Agent agent,
                    @Param("maintenant") Instant maintenant);

    /**
     * Statut d'un run lu en base par une requête scalaire : jamais servi par le cache de persistance d'un appelant (une action
     * opérateur lance l'avancement dans le rappel « après commit » de sa transaction, dont le contexte garde des runs périmés).
     */
    @Query("select r.status from Run r where r.id = :id")
    RunStatus statutDe(@Param("id") Long id);

    /** {@code [statut, instance, tentative]} d'un run : garde de lancement ({@code RunStateService.tentativeLancable}, #147). */
    @Query("select r.status, r.instanceId, r.attempt from Run r where r.id = :id")
    List<Object[]> gardeDeLancement(@Param("id") Long id);

    /**
     * Nombre de runs non terminés par job et statut (métriques de parallélisme) : sans jointure sur {@code job} (213 000 lignes
     * lues en entier toutes les 5 s par réplique à 200 000 jobs, #147) ; le type est résolu par l'appelant (cache).
     */
    @Query("select r.job.id, r.status, count(r) from Run r where r.status in :statuts group by r.job.id, r.status")
    List<Object[]> compterActifsParJobEtStatut(@Param("statuts") List<RunStatus> statuts);

    /** Productions, parmi celles-ci, qui ont au moins un run PENDING (avancement ciblé, #148 : relecture utile seulement). */
    @Query("select distinct r.production.id from Run r where r.production.id in :productionIds"
            + " and r.status = com.homelab.app.domain.RunStatus.PENDING")
    List<Long> productionsAvecRunPending(@Param("productionIds") java.util.Collection<Long> productionIds);

    /**
     * Productions dont un run a été conclu depuis {@code depuis} par une AUTRE instance (#148) : son réveil, émis sur cette
     * instance, s'y perd quand elle ne porte pas le lease (déploiement, bascule). Index {@code idx_run_fin_enregistree}.
     */
    @Query("select distinct r.production.id from Run r where r.finEnregistreeLe > :depuis and r.instanceId <> :moi")
    List<Long> productionsFiniesAilleurs(@Param("depuis") java.time.Instant depuis, @Param("moi") String moi);

    /** Runs de plusieurs productions avec job, environnement, étape et production, en une seule requête. */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "chainStep", "production", "production.chain"})
    @Query("select r from Run r where r.production.id in :productionIds order by r.id")
    List<Run> chargerDesProductions(@Param("productionIds") java.util.Collection<Long> productionIds);

    /**
     * Combinaisons (production, statut du run, type du job) des productions de statut donné : de quoi décider, en une requête,
     * quelles productions ont du travail, sans les lire une à une.
     */
    @Query("select r.production.id, r.status, r.job.type from Run r where r.production.status in :statuts "
            + "and (r.production.scheduledAt is null or r.production.scheduledAt <= :now) "
            + "group by r.production.id, r.status, r.job.type")
    List<Object[]> statutsParProduction(@Param("statuts") List<com.homelab.app.domain.ProductionStatus> statuts,
                                        @Param("now") Instant now);

    /** Runs d'une production avec leur job, l'application du job et leur étape (une seule requête, sans lectures une à une). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "chainStep", "production", "production.chain"})
    @Query("select r from Run r where r.production.id = :productionId order by r.id")
    List<Run> chargerDeLaProduction(@Param("productionId") Long productionId);

    /** Nombre de runs d'un statut pour un type de job (limite de runs K8S_JOB simultanés). */
    @org.springframework.data.jpa.repository.Query("select count(r) from Run r where r.status = :statut and r.job.type = :type")
    long compter(@org.springframework.data.repository.query.Param("statut") RunStatus statut,
                 @org.springframework.data.repository.query.Param("type") com.homelab.app.domain.JobType type);

    List<Run> findByProductionIdAndChainStepId(Long productionId, Long chainStepId);

    List<Run> findByStatusIn(List<RunStatus> statuses);

    /** Vrai si l'étape a déjà été exécutée (au moins un run) : elle sera retirée plutôt que supprimée. */
    boolean existsByChainStepId(Long chainStepId);

    /** Production d'un run, en projection scalaire (ne charge pas les entités avant un verrou). */
    @Query("select r.production.id from Run r where r.id = :id")
    java.util.Optional<Long> findProductionIdById(@Param("id") Long id);

    /**
     * Statuts des runs d'une production, lus en base (projection scalaire : jamais servie par le cache
     * de premier niveau, contrairement aux entités déjà chargées dans le contexte de persistance).
     */
    @Query("select r.status from Run r where r.production.id = :productionId")
    List<RunStatus> findStatusesByProductionId(@Param("productionId") Long productionId);

    /** Runs dans l'état donné dont le dépassement de durée n'a pas encore été alerté. */
    List<Run> findByStatusAndOverrunAlertedFalse(RunStatus status);

    /**
     * Réserve l'alerte de dépassement d'un run : 1 si cet appel a posé le drapeau, 0 s'il l'était déjà
     * ou si le run n'est plus RUNNING (terminé entre la lecture et la réservation) ; seul l'appelant qui
     * obtient 1 envoie l'alerte, y compris entre deux répliques.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE run SET overrun_alerted = TRUE WHERE id = :id AND overrun_alerted = FALSE"
           + " AND status = 'RUNNING'",
           nativeQuery = true)
    int claimOverrunAlert(@Param("id") Long id);

    /**
     * Reprise : remet en WAITING les runs de la production dont le statut figure dans {@code statuts},
     * compteurs remis à zéro (tentative, code retour, dates, prochain essai, sortie) et alerte de
     * dépassement réarmée ; le marquage « forcé » (historique) est conservé.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :waiting, r.attempt = 0, r.exitCode = null," +
           " r.startedAt = null, r.endedAt = null, r.finEnregistreeLe = null, r.retardMs = null, r.nextAttemptAt = null, r.outputRef = null," +
           " r.overrunAlerted = false" +
           " where r.production.id = :productionId and r.status in :statuts" +
           " and not (r.status = com.homelab.app.domain.RunStatus.SKIPPED and r.skippedByOperator = true)")
    int resetForResume(@Param("productionId") Long productionId,
                       @Param("statuts") List<RunStatus> statuts,
                       @Param("waiting") RunStatus waiting);

    /** Instance qui lance un run local, posée juste après son CAS PENDING -> RUNNING (V36). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "update run set instance_id = :instance where id = :id", nativeQuery = true)
    int poserInstance(@Param("id") Long id, @Param("instance") String instance);

    /** Runs RUNNING lancés par une instance, pour les types donnés (vidange, orphelins). */
    @Query("select r from Run r where r.status = com.homelab.app.domain.RunStatus.RUNNING and r.instanceId = :instance"
           + " and r.job.type in :types")
    List<Run> runningLancesPar(@Param("instance") String instance,
                               @Param("types") java.util.Collection<com.homelab.app.domain.JobType> types);

    @Query("select count(r) from Run r where r.status = com.homelab.app.domain.RunStatus.RUNNING and r.instanceId = :instance"
           + " and r.job.type in :types")
    long compterRunningLancesPar(@Param("instance") String instance,
                                 @Param("types") java.util.Collection<com.homelab.app.domain.JobType> types);

    /** Transition compare-and-swap (jalon 2). Retourne 1 si l'état attendu était actuel. */
    default int cas(Long id, RunStatus expected, RunStatus target, Instant startedAt, Instant endedAt) {
        return casAvecFin(id, expected, target, startedAt, endedAt, finEnregistree(target));
    }

    /**
     * CAS qui pose aussi le résultat (#147) : code de retour, sortie et détails dans la même requête que la transition
     * (sortie ou détails nuls : valeur existante conservée). Remplace CAS + relecture + sauvegarde de l'entité complète,
     * qui coûtait trois requêtes par fin de run. Même nom que {@link #cas(Long, RunStatus, RunStatus, Instant, Instant)} :
     * l'émission temps réel ({@code EmissionParAspect}) s'y applique.
     */
    default int cas(Long id, RunStatus expected, RunStatus target, Instant startedAt, Instant endedAt,
                    Integer exitCode, String outputRef, String details) {
        return casAvecResultat(id, expected, target, startedAt, endedAt, finEnregistree(target), exitCode, outputRef, details);
    }

    /**
     * {@link #cas(Long, RunStatus, RunStatus, Instant, Instant, Integer, String, String)} limité à une tentative (#159) :
     * le résultat d'une tentative périmée (run relancé entre-temps) ne conclut jamais la suivante.
     */
    default int cas(Long id, RunStatus expected, RunStatus target, Instant startedAt, Instant endedAt,
                    Integer exitCode, String outputRef, String details, int tentative) {
        return casAvecResultatTentative(id, expected, target, startedAt, endedAt, finEnregistree(target), exitCode, outputRef,
                details, tentative);
    }

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :target," +
           " r.startedAt = coalesce(r.startedAt, :startedAt)," +
           " r.endedAt = coalesce(:endedAt, r.endedAt)," +
           " r.finEnregistreeLe = :finEnregistree," +
           " r.exitCode = :exitCode," +
           " r.outputRef = coalesce(:outputRef, r.outputRef)," +
           " r.details = coalesce(:details, r.details)" +
           " where r.id = :id and r.status = :expected and coalesce(r.attempt, 0) = :tentative")
    int casAvecResultatTentative(@Param("id") Long id,
                                 @Param("expected") RunStatus expected,
                                 @Param("target") RunStatus target,
                                 @Param("startedAt") Instant startedAt,
                                 @Param("endedAt") Instant endedAt,
                                 @Param("finEnregistree") Instant finEnregistree,
                                 @Param("exitCode") Integer exitCode,
                                 @Param("outputRef") String outputRef,
                                 @Param("details") String details,
                                 @Param("tentative") int tentative);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :target," +
           " r.startedAt = coalesce(r.startedAt, :startedAt)," +
           " r.endedAt = coalesce(:endedAt, r.endedAt)," +
           " r.finEnregistreeLe = :finEnregistree," +
           " r.exitCode = :exitCode," +
           " r.outputRef = coalesce(:outputRef, r.outputRef)," +
           " r.details = coalesce(:details, r.details)" +
           " where r.id = :id and r.status = :expected")
    int casAvecResultat(@Param("id") Long id,
                        @Param("expected") RunStatus expected,
                        @Param("target") RunStatus target,
                        @Param("startedAt") Instant startedAt,
                        @Param("endedAt") Instant endedAt,
                        @Param("finEnregistree") Instant finEnregistree,
                        @Param("exitCode") Integer exitCode,
                        @Param("outputRef") String outputRef,
                        @Param("details") String details);

    /**
     * Heure serveur d'une transition vers un statut terminal (filigrane des cumuls de la page Runs, V37) ; nulle pour une
     * transition vers un statut actif (le run n'est pas fini).
     */
    static Instant finEnregistree(RunStatus target) {
        return target == RunStatus.DONE_OK || target == RunStatus.DONE_KO || target == RunStatus.SKIPPED
                || target == RunStatus.ABORTED ? Instant.now() : null;
    }

    /** {@link #cas} avec l'heure d'enregistrement de la fin ({@code fin_enregistree_le}, nulle hors statut terminal). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :target," +
           " r.startedAt = coalesce(r.startedAt, :startedAt)," +
           " r.endedAt = coalesce(:endedAt, r.endedAt)," +
           " r.finEnregistreeLe = :finEnregistree" +
           " where r.id = :id and r.status = :expected")
    int casAvecFin(@Param("id") Long id,
                   @Param("expected") RunStatus expected,
                   @Param("target") RunStatus target,
                   @Param("startedAt") Instant startedAt,
                   @Param("endedAt") Instant endedAt,
                   @Param("finEnregistree") Instant finEnregistree);

    /**
     * Référence de sortie d'un run, lue en base (projection scalaire : jamais servie par le cache de premier
     * niveau). Vide si le run n'existe pas ; {@code Optional} ne portant pas de valeur nulle, une référence
     * absente se lit {@code Optional.empty()} aussi.
     */
    @Query("select r.outputRef from Run r where r.id = :id")
    java.util.Optional<String> findOutputRefById(@Param("id") Long id);

    /** Pose la référence de sortie d'un run RUNNING (requête ciblée : ne réécrit jamais le statut). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.outputRef = :ref, r.details = :details where r.id = :id and r.status = :statut")
    int setOutputRef(@Param("id") Long id, @Param("ref") String ref, @Param("details") String details,
                     @Param("statut") RunStatus statut);

    /** Efface la référence de sortie d'un run dans l'état donné (début d'une nouvelle tentative). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.outputRef = null where r.id = :id and r.status = :statut")
    int clearOutputRef(@Param("id") Long id, @Param("statut") RunStatus statut);

    /** Met à jour uniquement le détail d'un run (requête ciblée, sans écraser les autres colonnes). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.details = :details where r.id = :id")
    int updateDetails(@Param("id") Long id, @Param("details") String details);

    /**
     * Renseigne la référence de sortie d'un run encore RUNNING (requête ciblée, sans écraser les autres
     * colonnes) : 1 si écrite, 0 si le run a changé d'état entre-temps (abort, reprise, autre instance).
     * À utiliser après le CAS PENDING -> RUNNING à la place d'un {@code save} de l'entité lue avant.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.outputRef = :outputRef" +
           " where r.id = :id and r.status = com.homelab.app.domain.RunStatus.RUNNING")
    int updateOutputRefIfRunning(@Param("id") Long id, @Param("outputRef") String outputRef);

    /**
     * Forçage OK d'un run : les runs SKIPPED de la production repartent en WAITING (compteurs remis à zéro,
     * alerte de dépassement réarmée).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :waiting, r.attempt = 0, r.exitCode = null," +
           " r.startedAt = null, r.endedAt = null, r.finEnregistreeLe = null, r.retardMs = null, r.nextAttemptAt = null, r.outputRef = null," +
           " r.overrunAlerted = false" +
           " where r.production.id = :productionId and r.status = :skipped and r.skippedByOperator = false")
    int resetSkippedForResume(@Param("productionId") Long productionId,
                              @Param("skipped") RunStatus skipped,
                              @Param("waiting") RunStatus waiting);

    /**
     * « Modifier le statut » vers un statut terminal (DONE_OK / DONE_KO) : écriture directe, gardée par le statut lu.
     * Début conservé s'il existe, fin et enregistrement de la fin posés, prochain essai effacé, code retour posé s'il
     * est nul.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :cible, r.startedAt = coalesce(r.startedAt, :maintenant), r.endedAt = :maintenant,"
           + " r.finEnregistreeLe = :maintenant, r.nextAttemptAt = null, r.exitCode = coalesce(r.exitCode, :code),"
           + " r.details = :details where r.id = :id and r.status = :attendu")
    int forcerTerminal(@Param("id") Long id, @Param("attendu") RunStatus attendu, @Param("cible") RunStatus cible,
                       @Param("maintenant") Instant maintenant, @Param("code") Integer code,
                       @Param("details") String details);

    /** « Modifier le statut » vers RUNNING : début maintenant, fin effacée, tentative incrémentée ; rien n'est lancé. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = com.homelab.app.domain.RunStatus.RUNNING, r.startedAt = :maintenant,"
           + " r.endedAt = null, r.finEnregistreeLe = null, r.nextAttemptAt = null,"
           + " r.attempt = coalesce(r.attempt, 0) + 1, r.details = :details where r.id = :id and r.status = :attendu")
    int forcerEnCours(@Param("id") Long id, @Param("attendu") RunStatus attendu, @Param("maintenant") Instant maintenant,
                      @Param("details") String details);

    /** « Modifier le statut » vers WAITING : le run repart comme un run neuf, le moteur réévalue ses dépendances. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = com.homelab.app.domain.RunStatus.WAITING, r.attempt = 0, r.exitCode = null,"
           + " r.startedAt = null, r.endedAt = null, r.finEnregistreeLe = null, r.retardMs = null,"
           + " r.nextAttemptAt = null, r.outputRef = null, r.overrunAlerted = false, r.details = :details"
           + " where r.id = :id and r.status = :attendu")
    int forcerEnAttente(@Param("id") Long id, @Param("attendu") RunStatus attendu, @Param("details") String details);

    /**
     * Marque un run comme sauté par un opérateur (requête ciblée ; jamais remis à zéro). Appelée dans la même
     * transaction que le CAS vers SKIPPED : le moteur ne voit jamais un SKIPPED « de propagation » transitoire.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE run SET skipped_by_operator = TRUE WHERE id = :id", nativeQuery = true)
    int marquerSautOperateur(@Param("id") Long id);

    /** Relance complète d'une production : retard et fin enregistrée effacés (sinon l'ancien retard serait recompté à la seconde fin). */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE run SET retard_ms = NULL, fin_enregistree_le = NULL WHERE production_id = :productionId", nativeQuery = true)
    int effacerRetardsEtFins(@Param("productionId") Long productionId);

    /** Relance complète d'une production : les sauts opérateur sont effacés (tous les runs repartent de zéro). */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE run SET skipped_by_operator = FALSE WHERE production_id = :productionId", nativeQuery = true)
    int effacerSautsOperateur(@Param("productionId") Long productionId);

    /** Marque un run comme forcé OK par un opérateur (requête ciblée ; jamais remis à zéro). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = "UPDATE run SET forced = TRUE WHERE id = :id", nativeQuery = true)
    int markForced(@Param("id") Long id);

    /**
     * Progression d'une attente par poll (FILE_WATCH) : état reconstructible ({@code output_ref}) et détails lisibles.
     * Requête ciblée conditionnée à {@code RUNNING} : un run terminé, annulé ou relancé entre-temps n'est jamais
     * écrasé. Renvoie 1 si la progression a été écrite. Transaction propre : appelée depuis les threads de
     * l'exécuteur, hors de toute transaction.
     */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("update Run r set r.outputRef = :outputRef, r.details = :details" +
           " where r.id = :id and r.status = com.homelab.app.domain.RunStatus.RUNNING")
    int updateProgression(@Param("id") Long id, @Param("outputRef") String outputRef,
                          @Param("details") String details);

    /** Renseigne la date de fin d'un run qui n'en a pas (requête ciblée). */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.endedAt = :endedAt where r.id = :id and r.endedAt is null")
    int setEndedAtIfNull(@Param("id") Long id, @Param("endedAt") Instant endedAt);

    /** Bornes d'un run terminé (projection interne de {@link #findRecentDurationsSeconds}). */
    record Bornes(Instant startedAt, Instant endedAt) {
    }

    /**
     * Bornes des derniers runs DONE_OK du job, les plus récents d'abord (date de fin, puis id).
     * Seuls les runs avec début et fin et une durée strictement positive sont retenus, et pas les runs
     * forcés OK (leur durée est celle d'un échec) ; le filtre est dans la requête pour que la limite de
     * la page porte sur des échantillons valides.
     */
    @Query("select new com.homelab.app.repository.RunRepository$Bornes(r.startedAt, r.endedAt) from Run r" +
           " where r.job.id = :jobId and r.status = com.homelab.app.domain.RunStatus.DONE_OK and r.forced = false" +
           " and r.startedAt is not null and r.endedAt is not null and r.endedAt > r.startedAt" +
           " order by r.endedAt desc, r.id desc")
    List<Bornes> findRecentBornes(@Param("jobId") Long jobId, Pageable page);

    /** Bornes d'un run terminé avec son identité (mode redis : écarter les productions que le magasin détient). */
    record BornesDe(Long runId, Long productionId, Instant startedAt, Instant endedAt) {
    }

    /** Comme {@link #findRecentBornes} avec l'identité de chaque run (mêmes filtres, même ordre). */
    @Query("select new com.homelab.app.repository.RunRepository$BornesDe(r.id, r.production.id, r.startedAt, r.endedAt) from Run r" +
           " where r.job.id = :jobId and r.status = com.homelab.app.domain.RunStatus.DONE_OK and r.forced = false" +
           " and r.startedAt is not null and r.endedAt is not null and r.endedAt > r.startedAt" +
           " order by r.endedAt desc, r.id desc")
    List<BornesDe> findRecentBornesDe(@Param("jobId") Long jobId, Pageable page);

    /** Durées en secondes (fractionnaires, précision milliseconde) calculées en Java, portable H2/PostgreSQL. */
    default List<Double> findRecentDurationsSeconds(Long jobId, Pageable page) {
        return findRecentBornes(jobId, page).stream()
                .map(b -> java.time.Duration.between(b.startedAt(), b.endedAt()).toMillis() / 1000.0)
                .toList();
    }

    /**
     * Runs qui mettent la production en erreur : tout ABORTED (arrêt opérateur), et les DONE_KO dont le job propage son
     * échec ({@code job.propagerErreur}). Lu en base (comptage scalaire).
     */
    @Query("select count(r) from Run r where r.production.id = :productionId and (r.status = com.homelab.app.domain.RunStatus.ABORTED"
            + " or (r.status = com.homelab.app.domain.RunStatus.DONE_KO and r.job.propagerErreur = true))")
    long compterErreursPropagees(@Param("productionId") Long productionId);

    /**
     * Reprise d'une production mise en erreur par un job ERREUR_APPLICATION : ses runs DONE_OK repassent en WAITING
     * (réévalués ; le drapeau de la production est effacé par l'appelant).
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update Run r set r.status = :waiting, r.attempt = 0, r.exitCode = null, r.startedAt = null, r.endedAt = null, r.finEnregistreeLe = null, r.retardMs = null,"
            + " r.nextAttemptAt = null, r.outputRef = null where r.production.id = :productionId"
            + " and r.status = com.homelab.app.domain.RunStatus.DONE_OK"
            + " and r.job.type = com.homelab.app.domain.JobType.ERREUR_APPLICATION")
    int resetErreursApplicationForResume(@Param("productionId") Long productionId, @Param("waiting") RunStatus waiting);

    /**
     * Runs en cours d'exécution côté agent : remis (PENDING -> RUNNING) et toujours RUNNING. Un run PENDING en attente
     * d'un nouvel essai garde {@code agent_id} et {@code remis_le} mais ne tourne plus : il n'est pas compté.
     */
    @Query("select count(r) from Run r where r.agent.id = :agentId"
           + " and r.status = com.homelab.app.domain.RunStatus.RUNNING")
    long compterRemisNonTermines(@Param("agentId") Long agentId);

    /**
     * Runs en échec des productions ouvertes, par chaîne : lignes {chaîne, nombre}. Un run en échec rend sa production
     * ouverte (y compris {@code DONE_OK}) ; seule une production sautée ({@code sautee}) ne compte jamais.
     */
    @Query("select r.production.chain.id, count(r) from Run r where r.status in :echecs "
            + "and r.production.status <> :sautee group by r.production.chain.id")
    List<Object[]> echecsParChaine(@Param("echecs") java.util.Collection<RunStatus> echecs,
                                   @Param("sautee") com.homelab.app.domain.ProductionStatus sautee);

    /** Runs en échec comptés production par production (mode redis, voir {@link #echecsParChaine}) : {chaîne, production, nombre}. */
    @Query("select r.production.chain.id, r.production.id, count(r) from Run r where r.status in :echecs "
            + "and r.production.status <> :sautee group by r.production.chain.id, r.production.id")
    List<Object[]> echecsParProduction(@Param("echecs") java.util.Collection<RunStatus> echecs,
                                       @Param("sautee") com.homelab.app.domain.ProductionStatus sautee);

    /** Supprime les runs de la production qui n'ont pas démarré (WAITING, ou SKIPPED par saut prévu) ; retourne leur nombre. */
    @org.springframework.data.jpa.repository.Modifying
    @Query("delete from Run r where r.production.id = :productionId and r.status in :statuts")
    int supprimerNonDemarres(@Param("productionId") Long productionId, @Param("statuts") java.util.Collection<RunStatus> statuts);

    /**
     * Identifiants des productions qui ont un run en échec ou arrêté (écran Exploitation, #265), hors productions SKIPPED.
     * La retenue des seuls derniers runs de chaque étape se fait en mémoire.
     */
    @Query("select distinct r.production.id from Run r where r.status in (com.homelab.app.domain.RunStatus.DONE_KO,"
            + " com.homelab.app.domain.RunStatus.ABORTED) and r.production.status <> com.homelab.app.domain.ProductionStatus.SKIPPED")
    List<Long> productionsAvecEchec();

    /** Productions actives dont le créneau est passé avant {@code limite} et qui ont un run en attente ou retenu (#265). */
    @Query("select distinct r.production.id from Run r where r.status in (com.homelab.app.domain.RunStatus.WAITING,"
            + " com.homelab.app.domain.RunStatus.PENDING, com.homelab.app.domain.RunStatus.HELD)"
            + " and r.production.status in (com.homelab.app.domain.ProductionStatus.PENDING, com.homelab.app.domain.ProductionStatus.RUNNING)"
            + " and r.production.scheduledAt < :limite")
    List<Long> productionsEnRetard(@Param("limite") Instant limite);

    /** Productions actives qui ont un run RUNNING démarré avant {@code limite} (dépassements de durée, #271). */
    @Query("select distinct r.production.id from Run r where r.status = com.homelab.app.domain.RunStatus.RUNNING"
            + " and r.startedAt < :limite")
    List<Long> productionsAvecRunDepuis(@Param("limite") Instant limite);

    /** Runs de ces productions avec leur job et leur étape (une requête). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = {"job", "chainStep", "production"})
    List<Run> findByProductionIdIn(java.util.Collection<Long> productionIds);

    /** Runs d'un job sur une période de dates de production (historique filtré par job, #267). */
    @Query("select r.id, r.production.id, r.production.dateProduction, r.chainStep.id, r.status from Run r"
            + " where r.job.id = :job and r.production.dateProduction between :du and :au")
    List<Object[]> duJobEntre(@Param("job") Long job, @Param("du") java.time.LocalDate du, @Param("au") java.time.LocalDate au);
}
