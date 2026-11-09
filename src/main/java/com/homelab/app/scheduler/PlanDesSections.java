package com.homelab.app.scheduler;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Variable;
import com.homelab.app.web.TriggerController.TriggerRequest;

import java.math.BigDecimal;
import java.util.List;

/**
 * Sections déclencheurs, variables et règle d'alerte d'une publication, validées : produites par
 * {@link ValidateurDesSections} (lectures seules), consommées par {@link ApplicateurDesSections}. Une section
 * nulle est absente du corps : elle reste inchangée. Les listes sont dans l'ordre du corps.
 */
record PlanDesSections(List<DeclencheurVoulu> declencheurs, List<VariableVoulue> variables, RegleVoulue alerte) {

    /** {@code existant} nul = nouveau déclencheur ; {@code calendrier} nul = sans calendrier. */
    record DeclencheurVoulu(JobTrigger existant, TriggerRequest champs, Calendar calendrier) {
    }

    /** {@code existante} nulle = nouvelle variable ; {@code valeur} nulle = valeur secrète inchangée. */
    record VariableVoulue(Variable existante, String nom, String valeur, boolean secret) {
    }

    /** Règle validée : facteur normalisé (une décimale), webhook nul = webhook global. */
    record RegleVoulue(boolean onFailure, boolean onOverrun, BigDecimal facteur, String webhook) {
    }
}
