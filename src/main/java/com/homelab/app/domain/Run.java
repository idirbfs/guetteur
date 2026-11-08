package com.homelab.app.domain;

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

    public Run() {
    }

    public Long getId() {
        return id;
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
}
