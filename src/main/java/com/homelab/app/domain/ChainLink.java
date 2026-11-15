package com.homelab.app.domain;

import jakarta.persistence.*;

/** Lien exécutable « from → to » entre deux chaînes (applications) : to attend from, même date de production. */
@Entity
@Table(name = "chain_link")
public class ChainLink {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "from_chain_id", nullable = false, updatable = false)
    private Long fromChainId;

    @Column(name = "to_chain_id", nullable = false, updatable = false)
    private Long toChainId;

    @Enumerated(EnumType.STRING)
    @Column(name = "condition", nullable = false, length = 16)
    private DependencyCondition condition = DependencyCondition.ON_SUCCESS;

    public ChainLink() {
    }

    public ChainLink(Long fromChainId, Long toChainId, DependencyCondition condition) {
        this.fromChainId = fromChainId;
        this.toChainId = toChainId;
        this.condition = condition;
    }

    public Long getId() { return id; }
    public Long getFromChainId() { return fromChainId; }
    public Long getToChainId() { return toChainId; }
    public DependencyCondition getCondition() { return condition; }
    public void setCondition(DependencyCondition condition) { this.condition = condition; }
}
