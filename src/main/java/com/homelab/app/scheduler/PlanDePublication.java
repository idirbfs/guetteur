package com.homelab.app.scheduler;

import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.web.JobController.JobRequest;

import java.util.List;

/**
 * Conception validée, prête à être appliquée : produite par {@link ChainDesignValidator} (lectures seules),
 * consommée par {@link ChainDesignApplier} (écritures). Les étapes sont dans l'ordre du corps.
 */
record PlanDePublication(List<EtapeVoulue> etapes, List<LienVoulu> liens) {

    /** Ce que la publication fait du job d'une étape. */
    enum ModeJob {
        /** Job existant utilisé tel quel (désigné par son id, ou champs identiques à l'existant). */
        UTILISER,
        /** Nouveau job, dans l'application de la chaîne. */
        CREER,
        /** Job existant modifié en place (non partagé, ou partagé avec confirmation). */
        MODIFIER,
        /** Job partagé laissé intact : une copie modifiée sert à cette étape. */
        DUPLIQUER
    }

    /** {@code existant} nul pour {@link ModeJob#CREER} ; {@code champs} nul pour {@link ModeJob#UTILISER}. */
    record ActionJob(ModeJob mode, Job existant, JobRequest champs) {
    }

    /**
     * {@code existante} nulle = nouvelle étape ; {@code ordre} = rang dans le corps ; {@code x}/{@code y}
     * nuls = position inchangée (les deux, ou aucun).
     */
    /** {@code consigne}, {@code action} : {@code null} = inchangé, chaîne vide = effacé. */
    record EtapeVoulue(String ref, ChainStep existante, String nom, int ordre, ActionJob job, Double x, Double y,
                       String consigne, String action) {
    }

    /** L'étape {@code toRef} dépend de l'étape {@code fromRef}. */
    record LienVoulu(String fromRef, String toRef, DependencyCondition condition) {
    }
}
