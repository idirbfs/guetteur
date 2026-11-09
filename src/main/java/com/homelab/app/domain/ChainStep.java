package com.homelab.app.domain;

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
}
