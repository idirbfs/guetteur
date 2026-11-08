package com.homelab.app.domain;

import jakarta.persistence.*;

import java.time.Instant;

/** Lease de leader du tick moteur (multi-instance). */
@Entity
@Table(name = "scheduler_lease")
public class EngineLease {

    @Id
    @Column(name = "lease_name", length = 64)
    private String leaseName;

    @Column(nullable = false, length = 128)
    private String holder;

    @Column(nullable = false)
    private Long epoch = 1L;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public EngineLease() {
    }

    public String getLeaseName() {
        return leaseName;
    }

    public void setLeaseName(String leaseName) {
        this.leaseName = leaseName;
    }

    public String getHolder() {
        return holder;
    }

    public void setHolder(String holder) {
        this.holder = holder;
    }

    public Long getEpoch() {
        return epoch;
    }

    public void setEpoch(Long epoch) {
        this.epoch = epoch;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
