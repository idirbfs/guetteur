package com.homelab.app.domain;

import jakarta.persistence.*;

/** Variable d'environnement injectée dans l'exécution des runs. */
@Entity
@Table(name = "variable")
public class Variable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 12)
    private VariableScope scope;

    /** Identifiant de l'application ou de la chaîne selon la portée. */
    @Column(name = "scope_id", nullable = false)
    private Long scopeId;

    @Column(nullable = false, length = 80)
    private String name;

    @Column(name = "var_value", nullable = false, columnDefinition = "text")
    private String value;

    @Column(nullable = false)
    private boolean secret;

    /** Compteur de modifications (empreinte des LANCER préparés ; pas un verrou optimiste). */
    @Column(name = "maj_version", nullable = false)
    private long majVersion;

    @PreUpdate
    void surModification() {
        majVersion++;
    }

    public Variable() {
    }

    public Long getId() {
        return id;
    }

    public VariableScope getScope() {
        return scope;
    }

    public void setScope(VariableScope scope) {
        this.scope = scope;
    }

    public Long getScopeId() {
        return scopeId;
    }

    public void setScopeId(Long scopeId) {
        this.scopeId = scopeId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getValue() {
        return value;
    }

    public void setValue(String value) {
        this.value = value;
    }

    public boolean isSecret() {
        return secret;
    }

    public void setSecret(boolean secret) {
        this.secret = secret;
    }

    /** Ne jamais afficher la valeur (secrets). */
    @Override
    public String toString() {
        return "Variable{id=" + id + ", scope=" + scope + ", scopeId=" + scopeId + ", name=" + name + "}";
    }
}
