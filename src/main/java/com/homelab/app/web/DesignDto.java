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
     * {@code comment} = commentaire de version facultatif.
     * <p>
     * Sections {@code triggers}, {@code variables}, {@code alertRule} : présente = état voulu complet de la
     * section (un déclencheur ou une variable de la chaîne absent de la liste est supprimé ; la règle d'alerte
     * est créée ou remplacée, jamais supprimée) ; absente ({@code null}) = inchangée.
     * <p>
     * Étapes et liens : {@code steps} et {@code dependencies} absents = listes vides (comportement d'origine,
     * le front de l'éditeur envoie toujours les deux), <em>sauf</em> si le corps ne porte ni l'une ni l'autre
     * et au moins une section : il ne publie alors que ses sections, étapes et liens inchangés
     * ({@link #etapesInchangees()}).
     */
    public record DesignRequest(Long version, String comment, List<StepDesign> steps,
                                List<DependencyDesign> dependencies, List<TriggerDesign> triggers,
                                List<VariableDesign> variables, AlertRuleDesign alertRule) {

        /** Corps sans section (forme d'origine de la publication). */
        public DesignRequest(Long version, String comment, List<StepDesign> steps,
                             List<DependencyDesign> dependencies) {
            this(version, comment, steps, dependencies, null, null, null);
        }

        /** Étapes du corps ; absentes = aucune. */
        @Override
        public List<StepDesign> steps() {
            return steps == null ? List.of() : steps;
        }

        /** Liens du corps ; absents = aucun. */
        @Override
        public List<DependencyDesign> dependencies() {
            return dependencies == null ? List.of() : dependencies;
        }

        /** Vrai si le corps ne publie que des sections : étapes et liens laissés tels quels. */
        public boolean etapesInchangees() {
            return steps == null && dependencies == null
                    && (triggers != null || variables != null || alertRule != null);
        }
    }

    /**
     * Déclencheur voulu de la chaîne : {@code id} nul = nouveau. Seuls les déclencheurs ciblant cette chaîne
     * sont concernés : {@code fields.targetId} absent vaut la chaîne publiée, une autre cible est refusée.
     */
    public record TriggerDesign(Long id, TriggerController.TriggerRequest fields) {
    }

    /**
     * Variable voulue de la chaîne (portée {@code CHAIN}) : {@code id} nul = nouvelle. Pour une variable déjà
     * secrète qui le reste, {@code value} absente ou égale au masque {@code ***} = valeur inchangée.
     */
    public record VariableDesign(Long id, String name, String value, Boolean secret) {
    }

    /** Règle d'alerte voulue : mêmes champs et mêmes règles que {@code PUT /chains/{id}/alert-rule}. */
    public record AlertRuleDesign(Boolean onFailure, Boolean onOverrun, java.math.BigDecimal overrunFactor,
                                  String webhookUrl) {
    }

    /**
     * Étape voulue : {@code id} nul = nouvelle étape ; {@code ref} unique dans le corps. {@code x} et
     * {@code y} : position de la boîte dans le graphe (nombres finis, valeur absolue au plus 100 000, les deux
     * ensemble) ; les deux absents ou nuls = position inchangée (une nouvelle étape n'en a alors pas).
     * {@code consigne} (2000 caractères au plus) et {@code actionConseillee} (geste de l'écran Exploitation) : absents = inchangés,
     * chaîne vide = effacés (#274).
     */
    public record StepDesign(String ref, Long id, String name, JobDesign job, Double x, Double y, String consigne,
                             String actionConseillee) {

        /** Étape sans position (forme d'origine). */
        public StepDesign(String ref, Long id, String name, JobDesign job) {
            this(ref, id, name, job, null, null);
        }

        /** Étape sans consigne ni geste conseillé : inchangés. */
        public StepDesign(String ref, Long id, String name, JobDesign job, Double x, Double y) {
            this(ref, id, name, job, x, y, null, null);
        }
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

    /**
     * Réponse : nouvelle version de la chaîne, identifiants résolus de chaque {@code ref} (vide si les étapes
     * sont inchangées), puis identifiants des déclencheurs et des variables dans l'ordre du corps (vides si la
     * section est absente).
     */
    public record DesignResult(long version, List<StepRef> steps, List<Long> triggerIds, List<Long> variableIds) {
    }

    public record StepRef(String ref, Long id, Long jobId) {
    }
}
