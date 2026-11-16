package com.homelab.app.scheduler;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.web.AuditDiff;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Libellés lisibles des changements réels d'une publication, pour le détail d'audit
 * {@code PUBLISH_CHAIN_DESIGN} : un libellé par changement, rien pour un élément inchangé. Les déplacements
 * de boîtes sont tenus à part ({@code MOVE_CHAIN_STEPS} quand ils sont seuls). Remplis par
 * {@link ChainDesignApplier} et {@link ApplicateurDesSections} au fil de l'application (comparaison avant /
 * après). Jamais écrits : le {@code taskPayload} d'un job (il peut contenir des jetons, seulement
 * « taskPayload modifié »), la valeur d'une variable qui est ou était secrète (« valeur modifiée ») et l'URL
 * d'un webhook (« webhookUrl modifiée »).
 */
final class ChangementsDePublication {

    /** La colonne {@code audit_log.details} est un TEXT : la liste est bornée. */
    static final int MAX = 200;

    private final List<String> libelles = new ArrayList<>();
    private final List<String> deplacements = new ArrayList<>();

    /** État d'un job avant modification, pour le comparer à l'état appliqué. */
    record EtatJob(String name, String description, JobType type, String taskPayload, Integer timeoutSeconds,
                   Integer retryCount, Integer retryDelaySeconds, Boolean enabled, String agent, Boolean propagerErreur,
                   Integer priorite, String sorties) {

        /** {@code agent} : le NOM de l'agent (un nom n'est pas un secret), jamais son jeton ni son empreinte. */
        static EtatJob de(Job j) {
            return new EtatJob(j.getName(), j.getDescription(), j.getType(), j.getTaskPayload(),
                    j.getTimeoutSeconds(), j.getRetryCount(), j.getRetryDelaySeconds(), j.getEnabled(),
                    j.getAgent() == null ? null : j.getAgent().getNom(), j.getPropagerErreur(), j.getPriorite(), j.getSorties());
        }
    }

    void etapeAjoutee(String nom) {
        libelles.add("étape ajoutée : " + nom);
    }

    void etapeRenommee(String ancien, String nouveau) {
        libelles.add("étape renommée : " + ancien + " → " + nouveau);
    }

    void jobDeLEtapeChange(String etape, String ancienJob, String nouveauJob) {
        libelles.add("job de l'étape changé : " + etape + " (" + ancienJob + " → " + nouveauJob + ")");
    }

    /** Étape absente du corps qui a des runs : conservée pour l'historique. */
    void etapeRetiree(String nom) {
        libelles.add("étape retirée : " + nom);
    }

    /** Étape absente du corps sans run : supprimée avec ses liens. */
    void etapeSupprimee(String nom) {
        libelles.add("étape supprimée : " + nom);
    }

    void lienAjoute(String prerequis, String etape, DependencyCondition condition) {
        libelles.add("lien ajouté : " + prerequis + " → " + etape + " (" + condition + ")");
    }

    void lienSupprime(String prerequis, String etape) {
        libelles.add("lien supprimé : " + prerequis + " → " + etape);
    }

    void conditionModifiee(String prerequis, String etape, DependencyCondition avant, DependencyCondition apres) {
        libelles.add("condition modifiée : " + prerequis + " → " + etape + " (" + avant + " → " + apres + ")");
    }

    private boolean jobsEcrits;
    private boolean codeEcrit;
    private boolean declencheursEcrits;
    private boolean variablesEcrites;
    private boolean alerteEcrite;

    boolean aEcritDesDeclencheurs() {
        return declencheursEcrits;
    }

    boolean aEcritDesVariables() {
        return variablesEcrites;
    }

    boolean aEcritLAlerte() {
        return alerteEcrite;
    }

    /** Vrai si la publication a créé, dupliqué ou modifié un job (droit {@code JOB:WRITE} requis). */
    boolean aEcritDesJobs() {
        return jobsEcrits;
    }

    /** Vrai si un job qui exécute du code a été créé, dupliqué ou modifié (ou l'était avant) : {@code JOB:EXECUTE_CODE}. */
    boolean aEcritDuCode() {
        return codeEcrit;
    }

    void codeConcerne(JobType... types) {
        for (JobType t : types) {
            if (t != null && t.executeDuCode()) {
                codeEcrit = true;
            }
        }
    }

    void jobCree(String nom) {
        jobsEcrits = true;
        libelles.add("job créé : " + nom);
    }

    void jobDuplique(String origine, String copie) {
        jobsEcrits = true;
        libelles.add("job dupliqué : " + origine + " → " + copie);
    }

    /**
     * Job modifié en place : chaque champ changé avec ancienne et nouvelle valeur, sauf le payload (masqué).
     * {@code autresChaines} non vide = job partagé modifié pour toutes les chaînes (avec confirmation).
     */
    void jobModifie(EtatJob avant, Job apres, List<String> autresChaines, String ressources) {
        jobsEcrits = true;
        String champs = new AuditDiff()
                .champ("name", avant.name(), apres.getName())
                .champ("description", avant.description(), apres.getDescription())
                .champ("type", avant.type(), apres.getType())
                .champMasque("taskPayload modifié", avant.taskPayload(), apres.getTaskPayload())
                .champ("timeoutSeconds", avant.timeoutSeconds(), apres.getTimeoutSeconds())
                .champ("retryCount", avant.retryCount(), apres.getRetryCount())
                .champ("retryDelaySeconds", avant.retryDelaySeconds(), apres.getRetryDelaySeconds())
                .champ("enabled", avant.enabled(), apres.getEnabled())
                .champ("propagerErreur", avant.propagerErreur(), apres.getPropagerErreur())
                .champ("sorties", avant.sorties(), apres.getSorties())
                .champ("agent", avant.agent(), apres.getAgent() == null ? null : apres.getAgent().getNom())
                .champ("priorite", avant.priorite(), apres.getPriorite())
                .champMasque("ressources " + ressources, null, ressources)
                .resume();
        if (autresChaines.isEmpty()) {
            libelles.add("job modifié : " + avant.name() + " (" + champs + ")");
        } else {
            libelles.add("job modifié pour toutes les chaînes : " + avant.name() + " (" + champs + ")"
                    + " ; autres chaînes : " + String.join(", ", autresChaines));
        }
    }

    /** Nouveau déclencheur : son type, et son expression ou son intervalle (jamais secrets). */
    void declencheurAjoute(JobTrigger t) {
        declencheursEcrits = true;
        String detail = t.getScheduleType() == ScheduleType.CRON ? " « " + t.getCronExpression() + " »"
                : t.getScheduleType() == ScheduleType.CYCLIC ? " toutes les " + t.getCycleSeconds() + " s" : "";
        libelles.add("déclencheur ajouté : " + t.getScheduleType() + detail);
    }

    /** {@code champs} : résumé « champ ancien → nouveau » de {@code ReglesDeDeclencheur.Etat}. */
    void declencheurModifie(Long id, String champs) {
        declencheursEcrits = true;
        libelles.add("déclencheur modifié : #" + id + " (" + champs + ")");
    }

    void declencheurSupprime(Long id) {
        declencheursEcrits = true;
        libelles.add("déclencheur supprimé : #" + id);
    }

    void variableAjoutee(String nom) {
        variablesEcrites = true;
        libelles.add("variable ajoutée : " + nom);
    }

    /** {@code champs} déjà masqués pour une variable secrète (« valeur modifiée »). */
    void variableModifiee(String nom, String champs) {
        variablesEcrites = true;
        libelles.add("variable modifiée : " + nom + " (" + champs + ")");
    }

    void variableSupprimee(String nom) {
        variablesEcrites = true;
        libelles.add("variable supprimée : " + nom);
    }

    /** {@code champs} : résumé de {@code ReglesDAlerte.Etat} (comparé aux valeurs par défaut si créée), webhook masqué. */
    void regleDAlerte(String champs) {
        alerteEcrite = true;
        libelles.add("règle d'alerte : " + champs);
    }

    /** Règle créée avec exactement les valeurs par défaut (aucun champ ne diffère, mais elle existe désormais). */
    void regleDAlerteCreeeParDefaut() {
        alerteEcrite = true;
        libelles.add("règle d'alerte : créée (valeurs par défaut)");
    }

    /**
     * Étape existante dont la position change. {@code ancienX}/{@code ancienY} nuls = elle n'en avait pas
     * (« placée »). Les déplacements ne sont pas des changements de contenu : liste à part, voir
     * {@link #aDesChangements()}. Une étape créée avec sa position n'est pas notée ici (« étape ajoutée »).
     */
    void etapeDeplacee(String nom, Double ancienX, Double ancienY, double x, double y) {
        String nouvelle = nombre(x) + " ; " + nombre(y);
        deplacements.add(ancienX == null || ancienY == null
                ? "étape placée : " + nom + " (" + nouvelle + ")"
                : "étape déplacée : " + nom + " (" + nombre(ancienX) + " ; " + nombre(ancienY) + " → " + nouvelle + ")");
    }

    /** Nombre sans zéros inutiles ni notation scientifique : {@code 12.0} donne « 12 », {@code 120.5} « 120.5 ». */
    private static String nombre(double valeur) {
        return BigDecimal.valueOf(valeur).stripTrailingZeros().toPlainString();
    }

    /** Vrai si la publication a changé du contenu (étapes, jobs, liens, sections), hors simples déplacements. */
    boolean aDesChangements() {
        return !libelles.isEmpty();
    }

    boolean aDesDeplacements() {
        return !deplacements.isEmpty();
    }

    /** Libellés de contenu dans l'ordre d'application, au plus {@link #MAX} (le dernier résume alors le reste). */
    List<String> libelles() {
        return borner(libelles);
    }

    /** Libellés des seuls déplacements, bornés comme {@link #libelles()}. */
    List<String> libellesDeDeplacement() {
        return borner(deplacements);
    }

    /** Libellés d'une publication normale : le contenu d'abord, puis les déplacements ; bornés ensemble. */
    List<String> libellesDePublication() {
        List<String> tous = new ArrayList<>(libelles);
        tous.addAll(deplacements);
        return borner(tous);
    }

    private static List<String> borner(List<String> tous) {
        if (tous.size() <= MAX) {
            return List.copyOf(tous);
        }
        List<String> bornes = new ArrayList<>(tous.subList(0, MAX - 1));
        bornes.add("… " + (tous.size() - (MAX - 1)) + " autres changements");
        return List.copyOf(bornes);
    }
}
