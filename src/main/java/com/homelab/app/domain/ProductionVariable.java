package com.homelab.app.domain;

import jakarta.persistence.*;

/**
 * Variable d'une production : entrée ({@code runId} nul : appel de webhook, sous-chaîne parente) ou sortie d'un run
 * (visible seulement tant que ce run est DONE_OK). Ne contient jamais de valeur de secret.
 */
@Entity
@Table(name = "production_variable")
public class ProductionVariable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "production_id", nullable = false)
    private Long productionId;

    @Column(name = "run_id")
    private Long runId;

    @Column(nullable = false, length = 80)
    private String name;

    @Column(name = "var_value", nullable = false, columnDefinition = "text")
    private String value;

    public ProductionVariable() {
    }

    public ProductionVariable(Long productionId, Long runId, String name, String value) {
        this.productionId = productionId;
        this.runId = runId;
        this.name = name;
        this.value = value;
    }

    public Long getId() {
        return id;
    }

    public Long getProductionId() {
        return productionId;
    }

    public Long getRunId() {
        return runId;
    }

    public String getName() {
        return name;
    }

    public String getValue() {
        return value;
    }

    /** Ne jamais afficher la valeur. */
    @Override
    public String toString() {
        return "ProductionVariable{production=" + productionId + ", run=" + runId + ", name=" + name + "}";
    }
}
