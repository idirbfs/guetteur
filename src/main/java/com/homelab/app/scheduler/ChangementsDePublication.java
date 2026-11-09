package com.homelab.app.scheduler;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.web.AuditDiff;

import java.util.ArrayList;
import java.util.List;

/**
 * Libellés lisibles des changements réels d'une publication, pour le détail d'audit
 * {@code PUBLISH_CHAIN_DESIGN} : un libellé par changement, rien pour un élément inchangé. Remplis par
 * {@link ChainDesignApplier} et {@link ApplicateurDesSections} au fil de l'application (comparaison avant /
 * après). Jamais écrits : le {@code taskPayload} d'un job (il peut contenir des jetons, seulement
 * « taskPayload modifié »), la valeur d'une variable qui est ou était secrète (« valeur modifiée ») et l'URL
 * d'un webhook (« webhookUrl modifiée »).
 */
final class ChangementsDePublication {

    /** La colonne {@code audit_log.details} est un TEXT : la liste est bornée. */
    static final int MAX = 200;

    private final List<String> libelles = new ArrayList<>();

    /** État d'un job avant modification, pour le comparer à l'état appliqué. */
    record EtatJob(String name, String description, JobType type, String taskPayload, Integer timeoutSeconds,
                   Integer retryCount, Integer retryDelaySeconds, Boolean enabled) {

        static EtatJob de(Job j) {
            return new EtatJob(j.getName(), j.getDescription(), j.getType(), j.getTaskPayload(),
                    j.getTimeoutSeconds(), j.getRetryCount(), j.getRetryDelaySeconds(), j.getEnabled());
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

    void jobCree(String nom) {
        libelles.add("job créé : " + nom);
    }

    void jobDuplique(String origine, String copie) {
        libelles.add("job dupliqué : " + origine + " → " + copie);
    }

    /**
     * Job modifié en place : chaque champ changé avec ancienne et nouvelle valeur, sauf le payload (masqué).
     * {@code autresChaines} non vide = job partagé modifié pour toutes les chaînes (avec confirmation).
     */
    void jobModifie(EtatJob avant, Job apres, List<String> autresChaines) {
        String champs = new AuditDiff()
                .champ("name", avant.name(), apres.getName())
                .champ("description", avant.description(), apres.getDescription())
                .champ("type", avant.type(), apres.getType())
                .champMasque("taskPayload modifié", avant.taskPayload(), apres.getTaskPayload())
                .champ("timeoutSeconds", avant.timeoutSeconds(), apres.getTimeoutSeconds())
                .champ("retryCount", avant.retryCount(), apres.getRetryCount())
                .champ("retryDelaySeconds", avant.retryDelaySeconds(), apres.getRetryDelaySeconds())
                .champ("enabled", avant.enabled(), apres.getEnabled())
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
        String detail = t.getScheduleType() == ScheduleType.CRON ? " « " + t.getCronExpression() + " »"
                : t.getScheduleType() == ScheduleType.CYCLIC ? " toutes les " + t.getCycleSeconds() + " s" : "";
        libelles.add("déclencheur ajouté : " + t.getScheduleType() + detail);
    }

    /** {@code champs} : résumé « champ ancien → nouveau » de {@code ReglesDeDeclencheur.Etat}. */
    void declencheurModifie(Long id, String champs) {
        libelles.add("déclencheur modifié : #" + id + " (" + champs + ")");
    }

    void declencheurSupprime(Long id) {
        libelles.add("déclencheur supprimé : #" + id);
    }

    void variableAjoutee(String nom) {
        libelles.add("variable ajoutée : " + nom);
    }

    /** {@code champs} déjà masqués pour une variable secrète (« valeur modifiée »). */
    void variableModifiee(String nom, String champs) {
        libelles.add("variable modifiée : " + nom + " (" + champs + ")");
    }

    void variableSupprimee(String nom) {
        libelles.add("variable supprimée : " + nom);
    }

    /** {@code champs} : résumé de {@code ReglesDAlerte.Etat} (comparé aux valeurs par défaut si créée), webhook masqué. */
    void regleDAlerte(String champs) {
        libelles.add("règle d'alerte : " + champs);
    }

    /** Règle créée avec exactement les valeurs par défaut (aucun champ ne diffère, mais elle existe désormais). */
    void regleDAlerteCreeeParDefaut() {
        libelles.add("règle d'alerte : créée (valeurs par défaut)");
    }

    /** Libellés dans l'ordre d'application, au plus {@link #MAX} (le dernier résume alors le reste). */
    List<String> libelles() {
        if (libelles.size() <= MAX) {
            return List.copyOf(libelles);
        }
        List<String> bornes = new ArrayList<>(libelles.subList(0, MAX - 1));
        bornes.add("… " + (libelles.size() - (MAX - 1)) + " autres changements");
        return List.copyOf(bornes);
    }
}
