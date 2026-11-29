package com.homelab.app.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;

@Entity
@Table(name = "chain_step")
public class ChainStep {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false)
    @JoinColumn(name = "chain_id", nullable = false)
    private Chain chain;

    @ManyToOne(optional = false)
    @JoinColumn(name = "job_id", nullable = false)
    private Job job;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(name = "order_hint", nullable = false)
    private Integer orderHint = 0;

    @Column(nullable = false)
    private boolean retired = false;

    /** Position de la boîte dans le graphe de conception ; nulle = pas de position (placement automatique). */
    @Column(name = "pos_x")
    private Double posX;

    @Column(name = "pos_y")
    private Double posY;

    /** Consigne d'exploitation (#274), affichée sur l'incident de l'étape ; jamais de secret (texte saisi en conception). */
    @Column(length = 2000)
    private String consigne;

    /** Geste conseillé sur l'incident (nom d'action de l'écran Exploitation : REPRENDRE, RELANCER…), nul = par défaut. */
    @Column(name = "action_conseillee", length = 16)
    private String actionConseillee;

    public String getConsigne() { return consigne; }
    public void setConsigne(String consigne) { this.consigne = consigne; }
    public String getActionConseillee() { return actionConseillee; }
    public void setActionConseillee(String actionConseillee) { this.actionConseillee = actionConseillee; }

    public ChainStep() {
    }

    public Long getId() {
        return id;
    }

    public Chain getChain() {
        return chain;
    }

    public void setChain(Chain chain) {
        this.chain = chain;
    }

    public Job getJob() {
        return job;
    }

    public void setJob(Job job) {
        this.job = job;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public Integer getOrderHint() {
        return orderHint;
    }

    public void setOrderHint(Integer orderHint) {
        this.orderHint = orderHint;
    }

    public boolean isRetired() {
        return retired;
    }

    public void setRetired(boolean retired) {
        this.retired = retired;
    }

    @JsonIgnore
    public Double getPosX() {
        return posX;
    }

    public void setPosX(Double posX) {
        this.posX = posX;
    }

    @JsonIgnore
    public Double getPosY() {
        return posY;
    }

    public void setPosY(Double posY) {
        this.posY = posY;
    }

    /**
     * Position lue par l'éditeur et le graphe d'exploitation (JSON {@code x}). Une étape retirée garde sa
     * position en base mais ne la renvoie jamais : son emplacement a pu être réoccupé depuis.
     */
    @JsonProperty("x")
    public Double getX() {
        return retired ? null : posX;
    }

    /** Voir {@link #getX()}. */
    @JsonProperty("y")
    public Double getY() {
        return retired ? null : posY;
    }
}
