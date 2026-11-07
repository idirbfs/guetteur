package com.homelab.app.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "chain_dependency")
public class ChainDependency {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** L'étape qui attend la fin d'une autre étape. */
    @ManyToOne(optional = false)
    @JoinColumn(name = "chain_step_id", nullable = false)
    private ChainStep step;

    /** L'étape prerequisite. */
    @ManyToOne(optional = false)
    @JoinColumn(name = "depends_on_step_id", nullable = false)
    private ChainStep dependsOnStep;

    @Enumerated(EnumType.STRING)
    @Column(name = "dependency_condition", nullable = false, length = 16)
    private DependencyCondition condition = DependencyCondition.ON_SUCCESS;

    public ChainDependency() {
    }

    public Long getId() {
        return id;
    }

    public ChainStep getStep() {
        return step;
    }

    public void setStep(ChainStep step) {
        this.step = step;
    }

    public ChainStep getDependsOnStep() {
        return dependsOnStep;
    }

    public void setDependsOnStep(ChainStep dependsOnStep) {
        this.dependsOnStep = dependsOnStep;
    }

    public DependencyCondition getCondition() {
        return condition;
    }

    public void setCondition(DependencyCondition condition) {
        this.condition = condition;
    }
}
