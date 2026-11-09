package com.homelab.app.web;

import com.homelab.app.domain.DependencyCondition;

import java.util.List;

/**
 * Contrat de la publication d'une conception de chaîne ({@code PUT /chains/{id}/design}) :
 * l'état voulu est envoyé en bloc, avec la version de la chaîne sur laquelle il a été conçu.
 */
public final class DesignDto {

    private DesignDto() {
    }

    /**
     * Corps de la publication. {@code version} = version de la chaîne lue par l'éditeur (verrou) ;
     * {@code comment} = commentaire de version facultatif ; listes absentes = vides.
     */
    public record DesignRequest(Long version, String comment, List<StepDesign> steps,
                                List<DependencyDesign> dependencies) {

        public DesignRequest {
            steps = steps == null ? List.of() : steps;
            dependencies = dependencies == null ? List.of() : dependencies;
        }
    }

    /** Étape voulue : {@code id} nul = nouvelle étape ; {@code ref} unique dans le corps. */
    public record StepDesign(String ref, Long id, String name, JobDesign job) {
    }

    /**
     * Job d'une étape : {@code id} seul = job utilisé tel quel ; {@code id} + {@code fields} = job modifié ;
     * {@code fields} seul = job créé. Un job utilisé par d'autres chaînes ne se modifie qu'avec
     * {@code confirmShared} (modifier pour toutes) ou {@code duplicate} (copie pour cette étape).
     * Des champs identiques au job existant ne sont pas une modification (job utilisé tel quel).
     * {@code fields.applicationId} est ignoré : un job créé l'est dans l'application de la chaîne.
     */
    public record JobDesign(Long id, JobController.JobRequest fields, Boolean confirmShared, Boolean duplicate) {

        /** Vrai si la publication modifie ce job existant lui-même (et non une copie). */
        public boolean modifieUnJobExistant() {
            return id != null && fields != null && !Boolean.TRUE.equals(duplicate);
        }
    }

    /** Lien voulu : l'étape {@code toRef} dépend de l'étape {@code fromRef}. */
    public record DependencyDesign(String fromRef, String toRef, DependencyCondition condition) {
    }

    /** Réponse : nouvelle version de la chaîne et identifiants résolus de chaque {@code ref}. */
    public record DesignResult(long version, List<StepRef> steps) {
    }

    public record StepRef(String ref, Long id, Long jobId) {
    }
}
