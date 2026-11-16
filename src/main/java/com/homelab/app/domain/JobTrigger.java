package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;

import java.time.Instant;
import java.time.LocalTime;

@Entity
@Table(name = "job_trigger")
public class JobTrigger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Pour l'instant seul CHAIN est utilisé par le moteur ; JOB conservé pour la granularité future. */
    @Enumerated(EnumType.STRING)
    @Column(name = "target_type", nullable = false, length = 16)
    private TargetType targetType = TargetType.CHAIN;

    /** Id de la chaîne (ou du job) déclenché. */
    @Column(name = "target_id", nullable = false)
    private Long targetId;

    @ManyToOne
    @JoinColumn(name = "calendar_id")
    private Calendar calendar;

    /** Décalage de la date de production : -1 = J-1 (défaut VTOM), 0 = J. */
    @Column(name = "production_date_offset", nullable = false)
    private Integer productionDateOffset = -1;

    @Enumerated(EnumType.STRING)
    @Column(name = "schedule_type", nullable = false, length = 16)
    private ScheduleType scheduleType;

    /** Expression cron (format Spring 6) pour CRON. */
    @Column(name = "cron_expression", length = 64)
    private String cronExpression;

    /** Intervalle en secondes pour CYCLIC. */
    @Column(name = "cycle_seconds")
    private Integer cycleSeconds;

    /** Début de la fenêtre d'exploitation pour CYCLIC (inclus). */
    @Column(name = "window_start_time")
    private LocalTime windowStartTime;

    /** Fin de la fenêtre pour CYCLIC (inclus). */
    @Column(name = "window_end_time")
    private LocalTime windowEndTime;

    @Enumerated(EnumType.STRING)
    @Column(name = "catch_up_policy", nullable = false, length = 16)
    private CatchUpPolicy catchUpPolicy = CatchUpPolicy.NONE;

    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    /** Dernier créneau (fire time) traité par le moteur — base du rattrapage. */
    @Column(name = "last_fired_at")
    private Instant lastFiredAt;

    /** SHA-256 hexadécimal du jeton du webhook (jamais le jeton lui-même, jamais sérialisé). */
    @JsonIgnore
    @Column(name = "webhook_token_hash", length = 64)
    private String webhookTokenHash;

    /** Champs du corps JSON devenant variables : une ligne « NOM=chemin.json » par variable. */
    @Column(name = "webhook_mapping", columnDefinition = "text")
    private String webhookMapping;

    /** Jeton en clair, renseigné seulement dans la réponse de la création ou de la rotation (jamais persisté). */
    @Transient
    private String webhookJeton;

    public JobTrigger() {
    }

    @JsonIgnore
    public String getWebhookTokenHash() {
        return webhookTokenHash;
    }

    public void setWebhookTokenHash(String webhookTokenHash) {
        this.webhookTokenHash = webhookTokenHash;
    }

    /** Vrai si un jeton est défini (le webhook accepte alors des appels). */
    @JsonProperty("webhookJetonDefini")
    public boolean isWebhookJetonDefini() {
        return webhookTokenHash != null;
    }

    public String getWebhookMapping() {
        return webhookMapping;
    }

    public void setWebhookMapping(String webhookMapping) {
        this.webhookMapping = webhookMapping;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getWebhookJeton() {
        return webhookJeton;
    }

    public void setWebhookJeton(String webhookJeton) {
        this.webhookJeton = webhookJeton;
    }

    public Long getId() {
        return id;
    }

    public TargetType getTargetType() {
        return targetType;
    }

    public void setTargetType(TargetType targetType) {
        this.targetType = targetType;
    }

    public Long getTargetId() {
        return targetId;
    }

    public void setTargetId(Long targetId) {
        this.targetId = targetId;
    }

    public Calendar getCalendar() {
        return calendar;
    }

    public void setCalendar(Calendar calendar) {
        this.calendar = calendar;
    }

    public Integer getProductionDateOffset() {
        return productionDateOffset;
    }

    public void setProductionDateOffset(Integer productionDateOffset) {
        this.productionDateOffset = productionDateOffset;
    }

    public ScheduleType getScheduleType() {
        return scheduleType;
    }

    public void setScheduleType(ScheduleType scheduleType) {
        this.scheduleType = scheduleType;
    }

    public String getCronExpression() {
        return cronExpression;
    }

    public void setCronExpression(String cronExpression) {
        this.cronExpression = cronExpression;
    }

    public Integer getCycleSeconds() {
        return cycleSeconds;
    }

    public void setCycleSeconds(Integer cycleSeconds) {
        this.cycleSeconds = cycleSeconds;
    }

    public LocalTime getWindowStartTime() {
        return windowStartTime;
    }

    public void setWindowStartTime(LocalTime windowStartTime) {
        this.windowStartTime = windowStartTime;
    }

    public LocalTime getWindowEndTime() {
        return windowEndTime;
    }

    public void setWindowEndTime(LocalTime windowEndTime) {
        this.windowEndTime = windowEndTime;
    }

    public CatchUpPolicy getCatchUpPolicy() {
        return catchUpPolicy;
    }

    public void setCatchUpPolicy(CatchUpPolicy catchUpPolicy) {
        this.catchUpPolicy = catchUpPolicy;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Instant getLastFiredAt() {
        return lastFiredAt;
    }

    public void setLastFiredAt(Instant lastFiredAt) {
        this.lastFiredAt = lastFiredAt;
    }
}
