package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

import java.time.Instant;

/** Une exécution d'un étape d'une chaîne (ou d'un job isolé) pour une production. */
@Entity
@Table(name = "run")
public class Run {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "production_id", nullable = false)
    private Production production;

    @ManyToOne
    @JoinColumn(name = "chain_step_id")
    private ChainStep chainStep;

    @ManyToOne(optional = false)
    @JoinColumn(name = "job_id", nullable = false)
    private Job job;

    @Column(name = "scheduled_at")
    private Instant scheduledAt;

    /** Date de la prochaine tentative (retry différé). */
    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private RunStatus status = RunStatus.WAITING;

    @Column(nullable = false)
    private Integer attempt = 0;

    @Column(name = "exit_code")
    private Integer exitCode;

    /** Référence du log / résultat (ex. nom du pod K8s, chemin de log). */
    @Column(name = "output_ref", columnDefinition = "text")
    private String outputRef;

    /** Détails libres du moteur (payload effectif, erreur...). */
    @Column(columnDefinition = "text")
    private String details;

    /**
     * Alerte de dépassement de durée déjà envoyée. Écrit uniquement par l'UPDATE conditionnel
     * {@code RunRepository.claimOverrunAlert} (jamais par la sauvegarde de l'entité, qui écraserait
     * le drapeau posé entre-temps par une autre réplique).
     */
    @Column(name = "overrun_alerted", nullable = false, insertable = false, updatable = false)
    private boolean overrunAlerted;

    /**
     * Run forcé OK par un opérateur (historique, conservé par les reprises). Écrit uniquement par
     * {@code RunRepository.markForced} ; exclu des échantillons de la durée prévue.
     */
    @Column(name = "forced", nullable = false, insertable = false, updatable = false)
    private boolean forced;

    /**
     * Run sauté volontairement par un opérateur (SKIPPED « sauté par l'opérateur », distinct du SKIPPED de
     * propagation). Écrit à l'insertion (saut prévu) ou par {@code RunRepository.marquerSautOperateur} dans la
     * transaction du CAS ; jamais réécrit par la sauvegarde de l'entité.
     */
    @Column(name = "skipped_by_operator", nullable = false, updatable = false)
    private boolean skippedByOperator;

    /*
     * Colonnes de la remise à un agent (R4) : insertable (fixtures, copies) mais jamais réécrites par la sauvegarde de
     * l'entité, qui les écraserait avec des valeurs lues avant la remise ou le RECU. Écrites seulement par les UPDATE
     * ciblés de RunRepository (remettreAgent, marquerRenvoi, marquerRecu), via RunStateService.
     */

    /** Identifiant de remise à un agent distant (UUID) : un seul run par identifiant ; nul hors type {@code AGENT}. */
    @Column(name = "lancement_id", length = 36, updatable = false)
    private String lancementId;

    /**
     * Instance du serveur qui a lancé ce run local (SHELL, HTTP…) : posée par le CAS PENDING -> RUNNING du moteur, jamais
     * par JPA (une entité périmée sauvegardée ne doit pas l'effacer). Nulle pour un run remis à un agent.
     */
    @Column(name = "instance_id", length = 64, insertable = false, updatable = false)
    private String instanceId;

    /**
     * Heure serveur de la transition vers un statut terminal (filigrane des cumuls de la page Runs) : posée par les
     * requêtes ciblées de transition, jamais par une sauvegarde d'entité (une entité périmée ne doit pas l'écraser) ;
     * seule la création d'un run déjà terminé (saut prévu) la pose par l'entité.
     */
    @Column(name = "fin_enregistree_le", updatable = false)
    private Instant finEnregistreeLe;

    /** Retard de démarrage mesuré pour le SLA (ms), écrit à part par {@code MetriquesSla} ; nul si non mesuré. */
    @Column(name = "retard_ms", insertable = false, updatable = false)
    private Long retardMs;

    /**
     * Agent figé sur le run à sa remise (PENDING -> RUNNING) : un changement d'agent du job ne déplace pas un run en cours.
     * Un run PENDING suit l'agent actuel de son job.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "agent_id", updatable = false)
    private Agent agent;

    /** Envoi (ou dernier renvoi) du LANCER à l'agent. */
    @Column(name = "remis_le", updatable = false)
    private Instant remisLe;

    /** Accusé RECU de l'agent (ou lancement cité dans les {@code enCours} de son BONJOUR). */
    @Column(name = "recu_le", updatable = false)
    private Instant recuLe;

    /**
     * Motif d'attente d'un run PENDING (« en attente de la ressource X »). Écrit uniquement par l'UPDATE ciblé
     * {@code RunRepository.poserMotifAttente} (la sauvegarde de l'entité ne le touche jamais).
     */
    @Column(name = "motif_attente", length = 255, insertable = false, updatable = false)
    private String motifAttente;

    public String getMotifAttente() {
        return motifAttente;
    }

    /**
     * Pour un run non persistant (mode redis : vue d'un run du magasin pour les écrans). Ces colonnes sont écrites par des
     * UPDATE ciblés ; ne jamais appeler ces setters sur une entité qui sera sauvegardée.
     */
    public void setMotifAttente(String motifAttente) {
        this.motifAttente = motifAttente;
    }

    public void setForced(boolean forced) {
        this.forced = forced;
    }

    public void setRetardMs(Long retardMs) {
        this.retardMs = retardMs;
    }

    public void setInstanceId(String instanceId) {
        this.instanceId = instanceId;
    }

    public Run() {
    }

    public Long getId() {
        return id;
    }

    /**
     * Pour un run non persistant (mode redis : l'état vit dans le magasin d'exécution, l'entité n'est qu'un porteur passé aux
     * exécuteurs, jamais sauvegardée par JPA). Ne jamais l'appeler sur une entité qui sera sauvegardée.
     */
    public void setId(Long id) {
        this.id = id;
    }

    public Production getProduction() {
        return production;
    }

    public void setProduction(Production production) {
        this.production = production;
    }

    public ChainStep getChainStep() {
        return chainStep;
    }

    public void setChainStep(ChainStep chainStep) {
        this.chainStep = chainStep;
    }

    public Job getJob() {
        return job;
    }

    public void setJob(Job job) {
        this.job = job;
    }

    public Instant getScheduledAt() {
        return scheduledAt;
    }

    public void setScheduledAt(Instant scheduledAt) {
        this.scheduledAt = scheduledAt;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(Instant nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public void setEndedAt(Instant endedAt) {
        this.endedAt = endedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public RunStatus getStatus() {
        return status;
    }

    public void setStatus(RunStatus status) {
        this.status = status;
    }

    public Integer getAttempt() {
        return attempt;
    }

    public void setAttempt(Integer attempt) {
        this.attempt = attempt;
    }

    public Integer getExitCode() {
        return exitCode;
    }

    public void setExitCode(Integer exitCode) {
        this.exitCode = exitCode;
    }

    public String getOutputRef() {
        return outputRef;
    }

    public void setOutputRef(String outputRef) {
        this.outputRef = outputRef;
    }

    public String getDetails() {
        return details;
    }

    public void setDetails(String details) {
        this.details = details;
    }

    public boolean isOverrunAlerted() {
        return overrunAlerted;
    }

    public boolean isForced() {
        return forced;
    }

    public boolean isSkippedByOperator() {
        return skippedByOperator;
    }

    public void setSkippedByOperator(boolean skippedByOperator) {
        this.skippedByOperator = skippedByOperator;
    }

    public Instant getFinEnregistreeLe() {
        return finEnregistreeLe;
    }

    public void setFinEnregistreeLe(Instant finEnregistreeLe) {
        this.finEnregistreeLe = finEnregistreeLe;
    }

    public Long getRetardMs() {
        return retardMs;
    }

    public String getInstanceId() {
        return instanceId;
    }

    public String getLancementId() {
        return lancementId;
    }

    public void setLancementId(String lancementId) {
        this.lancementId = lancementId;
    }

    /** Jamais sérialisé : l'entité Agent porte l'empreinte du jeton ; l'API n'expose que {@link #getAgentId()}. */
    @JsonIgnore
    public Agent getAgent() {
        return agent;
    }

    public void setAgent(Agent agent) {
        this.agent = agent;
    }

    /** Identifiant de l'agent (sans charger la relation paresseuse). */
    public Long getAgentId() {
        return agent == null ? null : agent.getId();
    }

    public Instant getRemisLe() {
        return remisLe;
    }

    public void setRemisLe(Instant remisLe) {
        this.remisLe = remisLe;
    }

    public Instant getRecuLe() {
        return recuLe;
    }

    public void setRecuLe(Instant recuLe) {
        this.recuLe = recuLe;
    }
}
