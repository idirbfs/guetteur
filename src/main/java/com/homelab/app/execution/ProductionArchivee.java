package com.homelab.app.execution;

import java.util.List;
import java.util.Set;

/**
 * Production close relue dans l'archive pour être rechargée dans le magasin ({@link MagasinExecutions#recharger}) : état de la
 * production et de ses runs, mise en erreur d'application et runs « forcés OK » (historique conservé par la reprise). Jamais de
 * secret ni de payload.
 */
public record ProductionArchivee(EtatProduction production, List<EtatRun> runs, boolean enErreur, String messageErreur,
                                 Set<Long> forces) {
}
