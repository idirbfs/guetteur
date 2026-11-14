package com.homelab.app.agent;

import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.EvenementTempsReel;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Réveille la remise des runs quand un run devient {@code PENDING} ailleurs que dans le tick de cette réplique : sur
 * un événement émis ici, ou lu dans l'outbox d'une autre réplique (le moteur tourne sur l'instance qui détient le lease,
 * l'agent peut être connecté à l'autre). Évite d'attendre la relecture « filet » de 5 s (spec §5.1).
 *
 * <p>Aucun travail ici : un test sur le type et le statut, puis {@link RemiseDesRuns#signalerRun} dépose la demande sur
 * le fil de remise. Cet abonné est appelé sur le thread de diffusion et sur le lecteur d'outbox : jamais de requête.
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
class ReveilRemiseParEvenement implements AbonneEvenements {

    private final RemiseDesRuns remise;

    ReveilRemiseParEvenement(RemiseDesRuns remise) {
        this.remise = remise;
    }

    @Override
    public void surEvenement(EvenementTempsReel evenement) {
        if (evenement.type() == EvenementTempsReel.Type.RUN_UPDATED && "PENDING".equals(evenement.statut())) {
            remise.signalerRun(evenement.runId());
        }
    }
}
