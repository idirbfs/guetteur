package com.homelab.app.execution;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;

/**
 * Issue d'une action d'opérateur. {@code avantRun} est le statut du run avant l'action (nul pour une action de production) ;
 * {@code statutProduction} celui de la production au moment du script ; {@code touches} le nombre de runs remis en jeu,
 * arrêtés ou créés. La couche supérieure en tire les mêmes messages 400 et 409 qu'en mode postgres.
 */
public record ResultatAction(Code code, RunStatus avantRun, ProductionStatus statutProduction, int touches) {

    public enum Code {
        /** L'action a été faite. */
        FAITE,
        /** Production ou run inconnu du magasin. */
        ABSENTE,
        /** Le statut du run ne permet pas l'action. */
        STATUT_REFUSE,
        /** Le statut de la production ne permet pas l'action. */
        PRODUCTION_REFUSEE,
        /** Reprise refusée : un run est en cours d'exécution. */
        RUN_EN_COURS,
        /** Reprise refusée : aucun run en échec et production sans mise en erreur. */
        RIEN_A_REPRENDRE
    }

    public boolean faite() {
        return code == Code.FAITE;
    }

    public static ResultatAction absente() {
        return new ResultatAction(Code.ABSENTE, null, null, 0);
    }

    public static ResultatAction faite(RunStatus avantRun, ProductionStatus statutProduction, int touches) {
        return new ResultatAction(Code.FAITE, avantRun, statutProduction, touches);
    }

    public static ResultatAction refus(Code code, RunStatus avantRun, ProductionStatus statutProduction) {
        return new ResultatAction(code, avantRun, statutProduction, 0);
    }
}
