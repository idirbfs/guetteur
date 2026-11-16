package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;

@Entity
@Table(name = "job")
public class Job {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "application_id", nullable = false)
    private Application application;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(columnDefinition = "text")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private JobType type;

    /** Script inline, spec Kubernetes ou définition HTTP selon le type. */
    @Column(columnDefinition = "text")
    private String taskPayload;

    @Column(name = "timeout_seconds", nullable = false)
    private Integer timeoutSeconds = 3600;

    @Column(name = "retry_count", nullable = false)
    private Integer retryCount = 0;

    @Column(name = "retry_delay_seconds", nullable = false)
    private Integer retryDelaySeconds = 60;

    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    /** Faux : l'échec (DONE_KO) de ce job ne met pas la production en erreur (job non critique). */
    @Column(name = "propager_erreur", nullable = false)
    private Boolean propagerErreur = Boolean.TRUE;

    /** Agent d'exécution distant d'un job de type {@code AGENT} (nul pour les autres types). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "agent_id")
    private Agent agent;

    /** Chaîne propriétaire (V21) ; nul pour un job sans propriétaire (jamais utilisé par une étape à la migration, ou créé par l'écran hérité). */
    @Column(name = "chain_id")
    private Long chainId;

    /** Job d'origine dont celui-ci est un exemplaire (migration V21), nul sinon. */
    @Column(name = "copie_de")
    private Long copieDe;

    /** Priorité de lancement (plus grand = plus prioritaire), 0 par défaut. */
    @Column(nullable = false)
    private Integer priorite = 0;

    public Integer getPriorite() {
        return priorite;
    }

    public void setPriorite(Integer priorite) {
        this.priorite = priorite == null ? 0 : priorite;
    }

    /** Sorties déclarées (HTTP : « NOM=chemin.json » ; SQL_SCRIPT : « NOM=colonne »), une par ligne ; nul si aucune. */
    @Column(columnDefinition = "text")
    private String sorties;

    public Job() {
    }

    public String getSorties() {
        return sorties;
    }

    public void setSorties(String sorties) {
        this.sorties = sorties;
    }

    public Long getChainId() {
        return chainId;
    }

    public void setChainId(Long chainId) {
        this.chainId = chainId;
    }

    public Long getCopieDe() {
        return copieDe;
    }

    public Long getId() {
        return id;
    }

    public Application getApplication() {
        return application;
    }

    public void setApplication(Application application) {
        this.application = application;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public JobType getType() {
        return type;
    }

    public void setType(JobType type) {
        this.type = type;
    }

    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.homelab.app.web.PayloadJobSerializer.class)
    public String getTaskPayload() {
        return taskPayload;
    }

    public void setTaskPayload(String taskPayload) {
        this.taskPayload = taskPayload;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public Integer getRetryCount() {
        return retryCount;
    }

    public void setRetryCount(Integer retryCount) {
        this.retryCount = retryCount;
    }

    public Integer getRetryDelaySeconds() {
        return retryDelaySeconds;
    }

    public void setRetryDelaySeconds(Integer retryDelaySeconds) {
        this.retryDelaySeconds = retryDelaySeconds;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Boolean getPropagerErreur() {
        return propagerErreur;
    }

    public void setPropagerErreur(Boolean propagerErreur) {
        this.propagerErreur = propagerErreur;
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
}
