package com.homelab.app.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "application_acl")
public class ApplicationAcl {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(optional = false, fetch = FetchType.LAZY)
    @JoinColumn(name = "application_id", nullable = false)
    private Application application;

    /** Groupe/profil autorisé (rapproché du claim "apps" du jeton par le code de l'application). */
    @Column(name = "group_code", nullable = false, length = 64)
    private String groupCode;

    public ApplicationAcl() {
    }

    public ApplicationAcl(Application application, String groupCode) {
        this.application = application;
        this.groupCode = groupCode;
    }

    public Long getId() {
        return id;
    }

    public Application getApplication() {
        return application;
    }

    public String getGroupCode() {
        return groupCode;
    }

    public void setGroupCode(String groupCode) {
        this.groupCode = groupCode;
    }
}
