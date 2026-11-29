package com.homelab.app.securite;

import java.util.Set;

import static com.homelab.app.securite.ActionDroit.EXECUTE;
import static com.homelab.app.securite.ActionDroit.EXECUTE_CODE;
import static com.homelab.app.securite.ActionDroit.READ;
import static com.homelab.app.securite.ActionDroit.WRITE;

/** Catalogue des types de droits : par application, ou globaux. */
public enum TypeDroit {
    CHAINE("des chaînes", false, Set.of(READ, WRITE)),
    JOB("des jobs", false, Set.of(READ, WRITE, EXECUTE_CODE)),
    VARIABLE("des variables", false, Set.of(READ, WRITE)),
    CONNEXION("des connexions", false, Set.of(READ, WRITE)),
    /** Ressources partagées (mutex, quotas) d'un environnement ; rattachées à l'environnement comme les connexions. */
    RESSOURCE("des ressources", false, Set.of(READ, WRITE)),
    CALENDRIER("des calendriers", false, Set.of(READ, WRITE)),
    DECLENCHEUR("des déclencheurs", false, Set.of(READ, WRITE)),
    ALERTE("des alertes", false, Set.of(READ, WRITE)),
    PLANNING("du planning", false, Set.of(READ)),
    PRODUCTION("des productions", false, Set.of(READ, EXECUTE)),
    AUDIT("de l'audit", false, Set.of(READ)),
    /** Mise en production : publier une conception (et restaurer une version) ; sans lui on ne peut que proposer. */
    MEP("des mises en production", false, Set.of(EXECUTE)),
    AGENT("des agents", true, Set.of(READ, WRITE)),
    ENVIRONNEMENT("des environnements", true, Set.of(READ, WRITE)),
    APPLICATION("des applications", true, Set.of(READ, WRITE)),
    ADMINISTRATION("de l'administration", true, Set.of(READ, WRITE));

    private final String complement;
    private final boolean global;
    private final Set<ActionDroit> actions;

    TypeDroit(String complement, boolean global, Set<ActionDroit> actions) {
        this.complement = complement;
        this.global = global;
        this.actions = actions;
    }

    public boolean global() {
        return global;
    }

    public Set<ActionDroit> actions() {
        return actions;
    }

    /**
     * Applicable à la portée globale : les types globaux, et (#281) connexions, ressources et calendriers, partageables
     * entre environnements ou sans propriétaire ; leur droit d'environnement ({@code ENV:<code>}) reste valable pour
     * les objets d'un environnement.
     */
    public boolean pourGlobal() {
        return global || this == CONNEXION || this == RESSOURCE || this == CALENDRIER;
    }

    /** Applicable à une portée d'environnement ({@code ENV:<code>}) : tous les types non globaux. */
    public boolean pourEnvironnement() {
        return !global;
    }

    /**
     * Applicable à une application seule ({@code APP:<id>}) : les types non globaux, sauf connexions et calendriers,
     * rattachés à l'environnement (comme les ressources).
     */
    public boolean pourApplication() {
        return !global && this != CONNEXION && this != CALENDRIER && this != RESSOURCE;
    }

    /** Complément du nom pour les libellés : « Lecture des connexions ». */
    String complement() {
        return complement;
    }
}
